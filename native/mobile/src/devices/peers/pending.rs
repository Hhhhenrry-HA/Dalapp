//! A pending dispatch belongs to one route and one typed receipt address.
//! Preserve the original vault map encoding at the persistence boundary so a
//! phone reopening after a lost reply can still look up the same request.
use super::contract::PeerAddress;
use dalapp_kernel::Target;
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::collections::BTreeMap;

#[derive(Serialize, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
enum VaultAddress {
    Lookup { target: Target },
    CommissionReceipt { target: Target },
    PostReceipt { room: i64 },
    LookupWork { target: Target, id: i64 },
}

impl From<PeerAddress> for VaultAddress {
    fn from(address: PeerAddress) -> Self {
        match address {
            PeerAddress::Send { target } => Self::Lookup { target },
            PeerAddress::Commission { target } => Self::CommissionReceipt { target },
            PeerAddress::SendGroup { room } => Self::PostReceipt { room },
            PeerAddress::ContinueWork { target, id } => Self::LookupWork { target, id },
        }
    }
}

impl From<VaultAddress> for PeerAddress {
    fn from(address: VaultAddress) -> Self {
        match address {
            VaultAddress::Lookup { target } => Self::Send { target },
            VaultAddress::CommissionReceipt { target } => Self::Commission { target },
            VaultAddress::PostReceipt { room } => Self::SendGroup { room },
            VaultAddress::LookupWork { target, id } => Self::ContinueWork { target, id },
        }
    }
}

#[derive(Clone)]
struct Entry {
    remote: bool,
    address: PeerAddress,
    request: String,
}

#[derive(Default, Clone)]
pub(super) struct Requests(Vec<Entry>);

impl Requests {
    pub(super) fn get(&self, remote: bool, address: &PeerAddress) -> Option<&str> {
        self.0
            .iter()
            .find(|entry| entry.remote == remote && &entry.address == address)
            .map(|entry| entry.request.as_str())
    }

    pub(super) fn insert(&mut self, remote: bool, address: PeerAddress, request: String) {
        self.remove(remote, &address);
        self.0.push(Entry {
            remote,
            address,
            request,
        });
    }

    pub(super) fn remove(&mut self, remote: bool, address: &PeerAddress) {
        self.0
            .retain(|entry| entry.remote != remote || &entry.address != address);
    }
}

impl Serialize for Requests {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        use serde::ser::Error as _;
        let mut rows = BTreeMap::new();
        for entry in &self.0 {
            // The original key was normalized through Value, not the struct's
            // field order. Preserve that byte representation on every write.
            let address = serde_json::to_value(VaultAddress::from(entry.address.clone()))
                .map_err(S::Error::custom)?;
            rows.insert(format!("{}:{address}", entry.remote), &entry.request);
        }
        rows.serialize(serializer)
    }
}

impl<'de> Deserialize<'de> for Requests {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        use serde::de::Error as _;
        let mut pending = Self::default();
        for (key, request) in BTreeMap::<String, String>::deserialize(deserializer)? {
            let (remote, address) = key
                .split_once(':')
                .ok_or_else(|| D::Error::custom("missing pending route"))?;
            let remote = remote.parse().map_err(D::Error::custom)?;
            let address = serde_json::from_str::<VaultAddress>(address)
                .map_err(D::Error::custom)?
                .into();
            if pending.get(remote, &address).is_some() {
                return Err(D::Error::custom("duplicate pending address"));
            }
            pending.insert(remote, address, request);
        }
        Ok(pending)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reopening_preserves_the_route_and_each_original_request() {
        let target = Target {
            home: "h".into(),
            assistant: "a".into(),
        };
        let addresses = [
            PeerAddress::Send {
                target: target.clone(),
            },
            PeerAddress::Commission {
                target: target.clone(),
            },
            PeerAddress::ContinueWork { target, id: 7 },
            PeerAddress::SendGroup { room: 7 },
        ];
        let mut requests = Requests::default();
        for (index, address) in addresses.iter().enumerate() {
            for remote in [false, true] {
                requests.insert(remote, address.clone(), format!("{index}-{remote}"));
            }
        }
        let bytes = serde_json::to_vec(&requests).unwrap();
        let mut restored: Requests = serde_json::from_slice(&bytes).unwrap();
        restored.remove(true, &addresses[1]);
        for (index, address) in addresses.iter().enumerate() {
            for remote in [false, true] {
                let expected = (!(remote && index == 1)).then(|| format!("{index}-{remote}"));
                assert_eq!(restored.get(remote, address), expected.as_deref());
            }
        }
    }
}
