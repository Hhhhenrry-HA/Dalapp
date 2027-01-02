//! Never replay an unconfirmed message. Keep only its id in the login's
//! encrypted Android vault slot, until a receipt or explicit dismissal.
use super::reply::{GuestRow, VisitPage};
use super::*;
use wire::{GuestCall, GuestFrame, GuestInvite, GuestRequest, client::{GuestFailure, GuestResult}};

#[derive(Serialize, Deserialize)]
struct Login {
    address: Address,
    assistant: String,
    secret: String,
    pending: Option<String>,
    joined: bool,
}

type Guests = BTreeMap<String, Login>;

fn clients(book: &Guests) -> Vec<GuestRow> {
    book.iter().map(|(id, item)| GuestRow {
        id: id.clone(),
        home: item.address.home.clone(),
        assistant: item.assistant.clone(),
        pending: item.pending.clone(),
        joined: item.joined,
    }).collect()
}

fn guests(book: &Guests, page: Option<VisitPage>) -> PhoneReply {
    PhoneReply::Guests { clients: clients(book), page }
}

pub(super) fn command(
    env: &mut JNIEnv,
    vault: &JObject,
    home: &str,
    method: &PhoneAction,
    cancel: &dyn Fn() -> bool,
) -> Result<PhoneReply> {
    use PhoneAction::*;
    let key = format!("phone-guest:{home}");
    let mut book: Guests = read(env, vault, &key)?;
    let (id, call) = match method {
        Clients => return Ok(guests(&book, None)),
        ForgetVisit { id, pending } => {
            if book.get(id).ok_or(Error::Missing)?.pending.as_ref() != pending.as_ref() {
                return Err(Error::Stale);
            }
            book.remove(id);
            save(env, vault, &key, &book)?;
            return Ok(guests(&book, None));
        }
        Join { letter } => {
            if letter.len() > 4096 { return Err(Error::Invalid); }
            let invite: GuestInvite = serde_json::from_str(letter).map_err(|_| Error::Invalid)?;
            if !invite.valid_for(home) { return Err(Error::Invalid); }
            let address = &invite.address;
            let id = crate::fingerprint(&format!("{}:{home}:{}:{}", address.home, invite.code, address.pin))[..32].to_owned();
            if !book.contains_key(&id) {
                if book.len() >= 32 { return Err(Error::Budget); }
                book.insert(id.clone(), Login {
                    address: address.clone(), assistant: invite.assistant.clone(),
                    secret: random()?, pending: None, joined: false,
                });
                // A lost join reply must be recoverable with this exact login.
                save(env, vault, &key, &book)?;
            }
            (id, GuestCall::Join(invite))
        }
        Visit { id, after } => {
            let access = book.get(id).ok_or(Error::Missing)?;
            (id.clone(), GuestCall::Visit(GuestRequest::Dialog {
                assistant: access.assistant.clone(), after: after.clone(),
            }))
        }
        Send { id, text, seen } => {
            let access = book.get_mut(id).ok_or(Error::Missing)?;
            if access.pending.is_some() {
                return Ok(PhoneReply::unresolved(PhoneProblem::Pending, access.pending.clone()));
            }
            if !access.joined || seen.compaction.is_some() { return Err(Error::Denied); }
            if !GuestRequest::valid_text(text) {
                return Ok(PhoneReply::failed(PhoneProblem::InvalidMessage));
            }
            let request = random()?[..32].to_owned();
            let input = GuestRequest::Send {
                assistant: access.assistant.clone(), request: request.clone(),
                text: text.clone(), selection: seen.selection, history: seen.history, policy: seen.policy,
            };
            access.pending = Some(request);
            save(env, vault, &key, &book)?;
            (id.clone(), GuestCall::Visit(input))
        }
        Receipt { id, request } | Dismiss { id, request } => {
            let access = book.get_mut(id).ok_or(Error::Missing)?;
            if access.pending.as_ref() != Some(request) { return Err(Error::Stale); }
            if matches!(method, Dismiss { .. }) {
                access.pending = None;
                save(env, vault, &key, &book)?;
                return Ok(PhoneReply::Reopen { clients: clients(&book), id: id.clone(), received: false });
            }
            (id.clone(), GuestCall::Visit(GuestRequest::Lookup {
                assistant: access.assistant.clone(), request: request.clone(),
            }))
        }
        _ => return Err(Error::Invalid),
    };
    let access = book.get_mut(&id).ok_or(Error::Missing)?;
    if call.assistant() != access.assistant { return Err(Error::Denied); }
    let frame = GuestFrame {
        home: access.address.home.clone(), phone: home.into(), visitor: id.clone(),
        secret: access.secret.clone(), call,
    };
    let pending = access.pending.clone();
    let outcome = wire::client::visit(&mut access.address, frame, cancel);
    let page = match outcome {
        Ok(GuestResult::Confirmed) => {
            access.pending = None;
            access.joined = true;
            if save(env, vault, &key, &book).is_err() {
                return Ok(PhoneReply::unresolved(PhoneProblem::SaveReceipt, pending));
            }
            return Ok(PhoneReply::Reopen { clients: clients(&book), id, received: true });
        }
        Ok(GuestResult::Joined(_)) => None,
        Ok(GuestResult::Dialog(page)) => Some(VisitPage::project(
            page, matches!(method, Visit { after: None, .. }), pending,
        )?),
        Err(failure) => {
            let sending = matches!(method, Send { .. });
            let problem = match failure {
                GuestFailure::Before(Error::Missing) => PhoneProblem::Offline,
                GuestFailure::Before(Error::Denied) => PhoneProblem::Identity,
                GuestFailure::Rejected(Error::Denied) => PhoneProblem::Denied,
                GuestFailure::Rejected(Error::Busy) => PhoneProblem::Busy,
                GuestFailure::Before(Error::Stale) | GuestFailure::Rejected(Error::Stale) => PhoneProblem::Stale,
                GuestFailure::Unknown => {
                    let problem = if sending || matches!(method, Receipt { .. }) {
                        PhoneProblem::Pending
                    } else { PhoneProblem::Other };
                    return Ok(PhoneReply::unresolved(problem, pending));
                }
                _ if sending => PhoneProblem::NotSent,
                _ => PhoneProblem::Other,
            };
            // Only the original send's proven rejection can cancel its marker.
            // A failed read, including a missing lookup, never clears it.
            if sending {
                access.pending = None;
                if save(env, vault, &key, &book).is_err() {
                    return Ok(PhoneReply::unresolved(PhoneProblem::ClearReceipt, pending));
                }
                return Ok(PhoneReply::failed(problem));
            }
            if matches!(method, Join { .. }) && matches!(problem, PhoneProblem::Denied) && !access.joined {
                book.remove(&id);
                save(env, vault, &key, &book)?;
            }
            return Ok(PhoneReply::unresolved(problem, pending));
        }
    };
    access.joined = true;
    save(env, vault, &key, &book)?;
    Ok(guests(&book, page))
}
