use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD_NO_PAD};
use mdns_sd::{ServiceDaemon, ServiceEvent};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use ssh2::{HashType, Session};
use std::{
    collections::BTreeMap,
    io::{Read, Write},
    net::{IpAddr, SocketAddr, TcpStream},
    time::{Duration, Instant},
};

#[derive(Clone, Deserialize, Serialize)]
pub struct Device {
    pub id: String,
    pub name: String,
    secret: String,
    pub(crate) fingerprint: String,
    addresses: Vec<IpAddr>,
    port: u16,
    #[serde(default)]
    pub paused: bool,
}

pub struct DiscoveredDevice {
    pub name: String,
    pub addresses: Vec<SocketAddr>,
    pub fingerprint: Option<String>,
}

pub type Addresses = BTreeMap<String, DiscoveredDevice>;

pub fn discover(duration: Duration) -> Result<Addresses> {
    let daemon = ServiceDaemon::new()?;
    let records = daemon.browse("_launcherlink._tcp.local.")?;
    let until = Instant::now() + duration;
    let mut found = BTreeMap::new();
    while let Ok(event) = records.recv_timeout(until.saturating_duration_since(Instant::now())) {
        if let ServiceEvent::ServiceResolved(info) = event {
            if let Some(id) = info.get_property_val_str("id") {
                let name = info.get_property_val_str("name").unwrap_or(id).to_owned();
                let endpoints = info
                    .get_addresses_v4()
                    .into_iter()
                    .map(|ip| SocketAddr::new(IpAddr::V4(ip), info.get_port()))
                    .collect();
                found.insert(
                    id.to_owned(),
                    DiscoveredDevice {
                        name,
                        addresses: endpoints,
                        fingerprint: info.get_property_val_str("fingerprint").map(str::to_owned),
                    },
                );
            }
        }
        if Instant::now() >= until {
            break;
        }
    }
    daemon.shutdown()?;
    Ok(found)
}

impl Device {
    pub fn same_pairing(&self, other: &Self) -> bool {
        self.id == other.id && self.fingerprint == other.fingerprint && self.secret == other.secret
    }

    pub fn connect(&self, mut recent: Vec<SocketAddr>) -> Result<(SocketAddr, Session)> {
        ensure!(!self.paused, "device_paused");
        recent.extend(
            self.addresses
                .iter()
                .map(|ip| SocketAddr::new(*ip, self.port)),
        );
        let connection = match self.try_addresses(recent) {
            Some(connection) => connection,
            None => discover(Duration::from_secs(2))?
                .remove(&self.id)
                .and_then(|entry| self.try_addresses(entry.addresses))
                .context("device_unreachable")?,
        };
        let status = Self::rpc(&connection.1, "device.status", &serde_json::json!({}))?;
        ensure!(
            status["result"]["device"] == self.id,
            "Wrong device identity"
        );
        ensure!(
            status["result"]["protocol"] == 2,
            "Update Launcher Link on the phone to use shared projects"
        );
        Ok(connection)
    }

    fn try_addresses(&self, addresses: Vec<SocketAddr>) -> Option<(SocketAddr, Session)> {
        addresses.into_iter().take(5).find_map(|addr| {
            self.session(addr, "launcher-link", &self.secret)
                .ok()
                .map(|session| (addr, session))
        })
    }

    pub fn session(&self, addr: SocketAddr, user: &str, secret: &str) -> Result<Session> {
        Self::authenticated_session(addr, user, secret, &self.fingerprint)
    }

    pub fn authenticated_session(
        addr: SocketAddr,
        user: &str,
        secret: &str,
        fingerprint: &str,
    ) -> Result<Session> {
        let stream = TcpStream::connect_timeout(&addr, Duration::from_secs(2))?;
        stream.set_read_timeout(Some(Duration::from_secs(65)))?;
        stream.set_write_timeout(Some(Duration::from_secs(65)))?;
        let mut session = Session::new()?;
        session.set_timeout(65000);
        session.set_tcp_stream(stream);
        session.handshake()?;
        let hash = session
            .host_key_hash(HashType::Sha256)
            .context("Missing host key")?;
        ensure!(
            format!("SHA256:{}", STANDARD_NO_PAD.encode(hash)) == fingerprint,
            "device_identity_mismatch"
        );
        session.userauth_password(user, secret)?;
        Ok(session)
    }

    pub fn rpc(session: &Session, method: &str, args: &Value) -> Result<Value> {
        let data = serde_json::to_vec(&serde_json::json!({"method":method,"arguments":args}))?;
        ensure!(data.len() <= 8 * 1024 * 1024, "Request is too large");
        let mut channel = session.channel_session()?;
        channel.exec("launcher-link-rpc")?;
        channel.write_all(&(data.len() as u32).to_be_bytes())?;
        channel.write_all(&data)?;
        channel.send_eof()?;
        let mut output = Vec::new();
        (&mut channel)
            .take(52 * 1024 * 1024)
            .read_to_end(&mut output)?;
        channel.wait_close()?;
        ensure!(channel.exit_status()? == 0, "Phone closed the tool request");
        Ok(serde_json::from_slice(&output)?)
    }
}
