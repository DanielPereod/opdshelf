//! Restrict article downloads to public web destinations, including every redirect.

use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use reqwest::Url;
use std::net::{IpAddr, SocketAddr};

/// Exclude special-use networks from public unicast space, including translation
/// and transition prefixes. See the IANA IPv4 and IPv6 special-purpose registries.
fn public_address(address: IpAddr) -> bool {
    match address {
        IpAddr::V4(address) => {
            !address.is_private()
                && !address.is_link_local()
                && !address.is_documentation()
                && !matches!(
                    address.octets(),
                    [0 | 127 | 224..=255, ..]
                        | [100, 64..=127, ..]
                        | [192, 0, 0, _]
                        | [192, 88, 99, _]
                        | [198, 18..=19, ..]
                )
        }
        IpAddr::V6(address) => {
            let [first, second, ..] = address.segments();
            (0x2000..=0x3fff).contains(&first)
                && !matches!(
                    (first, second),
                    (0x2001, 0..=0x1ff | 0xdb8) | (0x2002, _) | (0x3fff, 0..=0xfff)
                )
        }
    }
}

/// Literal IPs bypass the connector's DNS resolver and need checking before sending.
pub(super) fn allowed(url: &Url) -> bool {
    if !matches!(url.scheme(), "http" | "https") || !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    match url.host() {
        Some(url::Host::Domain(_)) => true,
        Some(url::Host::Ipv4(address)) => public_address(address.into()),
        Some(url::Host::Ipv6(address)) => public_address(address.into()),
        None => false,
    }
}

fn checked_addresses(addresses: Vec<SocketAddr>) -> std::io::Result<Addrs> {
    if addresses.is_empty() || !addresses.iter().all(|address| public_address(address.ip())) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::PermissionDenied,
            "Destination unavailable",
        ));
    }
    Ok(Box::new(addresses.into_iter()))
}

/// Give the connector the exact addresses checked, without a second DNS lookup.
pub(super) struct PublicResolver;

impl Resolve for PublicResolver {
    fn resolve(&self, name: Name) -> Resolving {
        Box::pin(async move {
            let addresses = tokio::net::lookup_host((name.as_str(), 0)).await?;
            Ok(checked_addresses(addresses.collect())?)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_public_unicast_addresses_are_allowed() -> Result<(), std::net::AddrParseError> {
        for address in [
            "0.0.0.0",
            "10.1.1.1",
            "100.64.0.1",
            "127.0.0.1",
            "169.254.1.1",
            "172.16.0.1",
            "192.168.1.1",
            "192.0.2.1",
            "198.18.0.1",
            "224.0.0.1",
            "255.255.255.255",
            "::",
            "::1",
            "::ffff:127.0.0.1",
            "fc00::1",
            "fe80::1",
            "ff02::1",
            "2001:db8::1",
            "64:ff9b::1",
            "2002::1",
            "3fff::1",
        ] {
            assert!(!public_address(address.parse()?), "{address}");
        }
        for address in ["1.1.1.1", "172.32.0.1", "2606:4700:4700::1111"] {
            assert!(public_address(address.parse()?), "{address}");
        }
        Ok(())
    }

    #[test]
    fn mixed_or_empty_dns_answers_are_rejected() -> Result<(), std::net::AddrParseError> {
        let public = "1.1.1.1:0".parse()?;
        let private = "[::1]:0".parse()?;
        assert!(checked_addresses(vec![]).is_err());
        assert!(checked_addresses(vec![public, private]).is_err());
        assert!(checked_addresses(vec![public]).is_ok());
        Ok(())
    }
}
