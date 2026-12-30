//! The WebView deletion unit is a registrable domain. Long-lived access
//! remains per assistant and exact HTTPS origin, including the port.
use super::{Bridge, Code, Login, operation};
use jni::{
    JNIEnv,
    objects::{JString, JValue},
};
use url::Url;

pub(super) fn covers(host: &str, domain: &str) -> bool {
    host == domain
        || host
            .strip_suffix(domain)
            .is_some_and(|prefix| prefix.ends_with('.'))
}

fn domain(env: &mut JNIEnv, url: &Url) -> Bridge<Option<String>> {
    let Some(host) = url.domain() else {
        return Ok(None);
    };
    if host.ends_with('.')
        || !host
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'-'))
    {
        return Ok(None);
    }
    // Only a normalized hostname reaches Android's offline public suffix list.
    let result = env.with_local_frame(4, |env| -> jni::errors::Result<Option<String>> {
        let input = env.new_string(host)?;
        let raw = env
            .call_static_method(
                "com/henry/dalapp/network/BrowserDomains",
                "registrable",
                "(Ljava/lang/String;)Ljava/lang/String;",
                &[JValue::Object(&input)],
            )?
            .l()?;
        if raw.is_null() {
            return Ok(None);
        }
        let name: String = env.get_string(&JString::from(raw))?.into();
        Ok(Some(name))
    });
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Code::Unavailable);
    }
    let site = result.map_err(|_| Code::Unavailable)?;
    if site
        .as_ref()
        .is_some_and(|name| !name.contains('.') || !covers(host, name))
    {
        return Err(Code::Content);
    }
    Ok(site)
}

pub(super) fn scope(env: &mut JNIEnv, input: &str) -> Bridge<Option<String>> {
    let input = input.trim();
    let qualified;
    let address = if input.contains("://") {
        input
    } else {
        qualified = format!("https://{input}");
        &qualified
    };
    let Ok(url) = operation::address(address, false) else {
        return Ok(None);
    };
    domain(env, &url)
}

pub(super) fn forget(login: &mut Login, site: &str) -> Bridge<()> {
    let mut expired = Vec::new();
    for grant in &login.grants {
        let url = Url::parse(&grant.origin).map_err(|_| Code::Storage)?;
        if covers(url.host_str().ok_or(Code::Storage)?, site) {
            expired.push(grant.clone());
        }
    }
    for grant in expired {
        login.grants.remove(&grant);
    }
    Ok(())
}
