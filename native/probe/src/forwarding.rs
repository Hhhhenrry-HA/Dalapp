//! A host-bound inbox. The payload has no destination, credential, role, file or
//! callback address. Success proves admission only; the grant cannot poll results.
use dalapp_kernel::{Credential, Error, Grant, Home, Receipt, Result, Scope, Submission, Target};
use serde::Deserialize;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Note {
    request: String,
    text: String,
}

pub struct Inbox {
    grant: Grant,
    target: Target,
}
impl Inbox {
    pub fn enroll(home: &Home, owner: &Credential, target: &Target) -> Result<Self> {
        Ok(Self {
            grant: home.bind(owner, target, Scope::Forward)?,
            target: target.clone(),
        })
    }
    pub fn post(&self, home: &Home, body: &[u8]) -> Result<()> {
        if body.len() > 128 << 10 {
            return Err(Error::Invalid);
        }
        let note: Note = serde_json::from_slice(body).map_err(|_| Error::Invalid)?;
        let input = Submission {
            target: self.target.clone(),
            request: note.request,
            text: note.text,
            base: None,
        };
        match home.submit(&self.grant.credential, &input)? {
            Receipt::Accepted => Ok(()),
            Receipt::Admitted { .. } => Err(Error::Denied),
        }
    }
    pub fn revoke(self, home: &Home, owner: &Credential) -> Result<Grant> {
        home.revoke(owner, self.grant.id)?;
        Ok(self.grant)
    }
}
