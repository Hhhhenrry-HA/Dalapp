//! Release selection is independent of the Android installer. A redirect is
//! metadata only: never install an arbitrary URL supplied in the response.
use super::*;
use serde::Serialize;

const REPO: &str = "Hhhhenrry-HA/Dalapp";

fn version(value: &str) -> Bridge<[u32; 3]> {
    let mut parts = value.split('.');
    let mut out = [0; 3];
    for item in &mut out {
        let n = parts.next().ok_or(Code::Invalid)?;
        *item = n.parse().map_err(|_| Code::Invalid)?;
        if item.to_string() != n {
            return Err(Code::Invalid);
        }
    }
    parts.next().is_none().then_some(out).ok_or(Code::Invalid)
}

#[derive(Debug, PartialEq, Eq, Serialize)]
pub(super) struct ReleaseOffer {
    version: String,
    page: String,
    asset: String,
}

#[derive(Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(super) enum ReleaseSelection {
    Sources { latest: String, api: String },
    Available { offer: ReleaseOffer },
    Current,
}

fn release(installed: &str, location: &str) -> Bridge<ReleaseSelection> {
    let base = format!("https://github.com/{REPO}/releases");
    if location.is_empty() {
        return Ok(ReleaseSelection::Sources {
            latest: format!("{base}/latest"),
            api: format!("https://api.github.com/repos/{REPO}/releases/latest"),
        });
    }
    let tag = location
        .strip_prefix(&format!("{base}/tag/"))
        .unwrap_or(location);
    let available = tag.strip_prefix('v').ok_or(Code::Invalid)?;
    if version(available)? <= version(installed)? {
        return Ok(ReleaseSelection::Current);
    }
    Ok(ReleaseSelection::Available {
        offer: ReleaseOffer {
            version: available.to_owned(),
            page: format!("{base}/tag/{tag}"),
            asset: format!("{base}/download/{tag}/dalapp-{tag}.apk"),
        },
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_releaseInfo(
    env: JNIEnv,
    _class: JClass,
    installed: JByteArray,
    location: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        let read = |bytes: &JByteArray| {
            let raw = env.convert_byte_array(bytes).map_err(|_| Code::Invalid)?;
            String::from_utf8(raw).map_err(|_| Code::Invalid)
        };
        let result = release(&read(&installed)?, &read(&location)?)?;
        output(
            env,
            &serde_json::to_vec(&result).map_err(|_| Code::Invalid)?,
        )
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn release_redirect_and_api_must_select_the_same_newer_official_apk() {
        let root = format!("https://github.com/{REPO}/releases");
        let candidate = release("0.0.99", &format!("{root}/tag/v0.0.100")).unwrap();
        assert_eq!(candidate, release("0.0.99", "v0.0.100").unwrap());
        let ReleaseSelection::Available { offer } = candidate else {
            panic!("expected release offer")
        };
        assert_eq!(
            offer.asset,
            format!("{root}/download/v0.0.100/dalapp-v0.0.100.apk")
        );
        for url in [
            "https://example.invalid/tag/v0.1.0",
            "v1.0.0/other",
            "v1.0.0-beta",
        ] {
            assert!(release("0.0.99", url).is_err());
        }
        for installed in ["0.0.100", "0.1.0"] {
            assert_eq!(
                release(installed, "v0.0.100").unwrap(),
                ReleaseSelection::Current
            );
        }
    }
}
