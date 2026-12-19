use rcgen::{generate_simple_self_signed, CertifiedKey};
use sha2::{Digest, Sha256};

pub struct EphemeralTls {
    pub cert_pem: Vec<u8>,
    pub key_pem: Vec<u8>,
    pub fingerprint: String,
}

/// Generates an in-memory ephemeral self-signed certificate for the current LAN session.
pub fn generate_ephemeral_tls(local_ip: &str) -> Result<EphemeralTls, String> {
    let subject_alt_names = vec![
        "localhost".to_string(),
        "127.0.0.1".to_string(),
        local_ip.to_string(),
    ];

    let CertifiedKey { cert, key_pair } =
        generate_simple_self_signed(subject_alt_names).map_err(|e| e.to_string())?;

    let der = cert.der();
    let mut hasher = Sha256::new();
    hasher.update(der.as_ref());
    let digest = hasher.finalize();
    let fingerprint = format!("SHA256:{}", hex::encode_upper(digest));

    Ok(EphemeralTls {
        cert_pem: cert.pem().into_bytes(),
        key_pem: key_pair.serialize_pem().into_bytes(),
        fingerprint,
    })
}
