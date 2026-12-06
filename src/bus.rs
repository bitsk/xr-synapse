// SPDX-License-Identifier: GPL-3.0-or-later
use crate::contract::*;
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    io::Read,
    os::fd::{AsRawFd, OwnedFd},
    time::{Duration, Instant},
};
use xr_component_ipc::{Packet, SeqPacket};

const TTL: Duration = Duration::from_secs(20);
struct Peer {
    channel: SeqPacket,
    caps: BTreeSet<Capability>,
    created: Instant,
}
struct Provider {
    channel: SeqPacket,
    state: Option<State>,
    enrolled: Option<String>,
    features: BTreeSet<Feature>,
    offers: BTreeMap<String, Offer>,
    windows: BTreeMap<String, OwnedFd>,
    transition: Option<(String, State, Instant)>,
    pairing: Option<(String, String, Instant)>,
    idle: Instant,
    notices: u32,
}
struct Pending {
    owner: u64,
    alias: String,
    realm: Realm,
    offer: Offer,
    digest: String,
    until: Instant,
}
#[derive(Default)]
pub struct Bus {
    pub gate: Option<SeqPacket>,
    providers: BTreeMap<Realm, Provider>,
    peers: BTreeMap<u64, Peer>,
    next: u64,
    pending: Option<Pending>,
    otp: Option<(String, String, Instant)>,
}
fn nonce() -> Result<String> {
    let mut bytes = [0u8; 24];
    fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}
fn denial() -> Value {
    json!({"ok":false,"error":"denied"})
}
fn verified_digest(d: &str) -> bool {
    d.len() == 64 && d.bytes().all(|c| c.is_ascii_hexdigit())
}
impl Bus {
    pub fn add(&mut self, realm: Realm, channel: SeqPacket) -> Result<()> {
        ensure!(!self.providers.contains_key(&realm), "duplicate realm");
        self.providers.insert(
            realm,
            Provider {
                channel,
                state: None,
                enrolled: None,
                features: BTreeSet::new(),
                offers: BTreeMap::new(),
                windows: BTreeMap::new(),
                transition: None,
                pairing: None,
                idle: Instant::now(),
                notices: 0,
            },
        );
        Ok(())
    }
    pub fn connect(&mut self, channel: SeqPacket) {
        if self.peers.len() >= 64 {
            return;
        }
        self.next += 1;
        self.peers.insert(
            self.next,
            Peer {
                channel,
                caps: BTreeSet::new(),
                created: Instant::now(),
            },
        );
    }
    fn schedule(&mut self, realm: Realm, state: State) -> Result<Value> {
        ensure!(state != State::Idle, "idle is observed only");
        let p = self.providers.get_mut(&realm).context("unavailable")?;
        ensure!(
            p.features.contains(&Feature::Schedule)
                && (realm == Realm::Waydroid || p.enrolled.is_some()),
            "not enrolled"
        );
        if let Some((_, pending, _)) = &p.transition {
            ensure!(*pending == state, "conflicting transition");
            return Ok(json!({"ok":true,"status":"dispatched"}));
        }
        if p.state == Some(state) {
            return Ok(json!({"ok":true,"status":"already_applied"}));
        }
        let request = nonce()?;
        p.channel
            .send_nowait(&json!({"op":"schedule","request":request,"state":state}))?;
        p.transition = Some((request, state, Instant::now() + TTL));
        Ok(json!({"ok":true,"status":"dispatched"}))
    }
    fn request(&mut self, owner: u64, peer: &mut Peer, packet: Packet) -> Result<Value> {
        ensure!(packet.fds.is_empty(), "control cannot send descriptors");
        let req: Request = serde_json::from_value(packet.message)?;
        let need = match req {
            Request::Hello {
                version,
                capabilities,
            } => {
                ensure!(
                    version == 1 && peer.caps.is_empty() && !capabilities.is_empty(),
                    "invalid negotiation"
                );
                peer.caps = capabilities;
                return Ok(json!({"ok":true,"version":1,"capabilities":peer.caps}));
            }
            Request::Status {} => Capability::Status,
            Request::OpenApp { .. } => Capability::OpenApp,
            Request::Schedule { .. } => Capability::Schedule,
            Request::RequestGate { .. } => Capability::RequestGate,
        };
        ensure!(peer.caps.contains(&need), "unnegotiated capability");
        match req {
            Request::OpenApp { app } => {
                let p = self
                    .providers
                    .get(&Realm::CloudAndroid)
                    .context("provider unavailable")?;
                ensure!(
                    p.enrolled.is_some()
                        && p.state == Some(State::Active)
                        && p.transition.is_none()
                        && p.features.contains(&Feature::Launch),
                    "inactive Android provider"
                );
                ensure!(
                    !app.trim().is_empty()
                        && app.chars().count() <= 180
                        && !app.chars().any(char::is_control),
                    "invalid application selector"
                );
                p.channel.send_nowait(&json!({"op":"open_app","app":app}))?;
                Ok(json!({"ok":true,"status":"dispatched"}))
            }
            Request::Status {} => {
                let realms:Vec<_>=Realm::ALL.iter().map(|r|{
                    let p=self.providers.get(r).filter(|p|p.state.is_some());
                    let offers:Vec<_>=p.into_iter().flat_map(|p|p.offers.iter()).map(|(alias,o)|json!({"id":alias,"action":o.action})).collect();
                    json!({"realm":r,"state":p.and_then(|p|p.state),"offers":offers,
                        "windows":p.map_or(0,|p|p.windows.len()), "notifications":p.map_or(0,|p|p.notices)})
                }).collect();
                Ok(json!({"ok":true,"realms":realms}))
            }
            Request::Schedule { realm, state } => self.schedule(realm, state),
            Request::RequestGate { realm, offer } => {
                ensure!(self.pending.is_none(), "gate busy");
                let p = self.providers.get(&realm).context("unavailable")?;
                let alias = offer;
                let offer = p.offers.get(&alias).context("unavailable offer")?.clone();
                ensure!(
                    offer.action == Action::Pair || p.enrolled.as_ref() == Some(&offer.peer_digest),
                    "unknown peer"
                );
                let digest = format!(
                    "{:x}",
                    Sha256::digest(serde_json::to_vec(&(
                        "xr-synapse.v1",
                        nonce()?,
                        owner,
                        realm,
                        &offer
                    ))?)
                );
                self.gate.as_ref().context("no physical gate")?.send_nowait(&json!({"op":"prompt","digest":digest,
                    "realm":realm,"action":offer.action,"resource":offer.resource,"destination":offer.destination,
                    "peer_digest":offer.peer_digest,"resource_digest":offer.resource_digest}))?;
                self.pending = Some(Pending {
                    owner,
                    alias,
                    realm,
                    offer,
                    digest,
                    until: Instant::now() + TTL,
                });
                Ok(json!({"ok":true,"status":"pending_physical"}))
            }
            Request::Hello { .. } => unreachable!(),
        }
    }
    fn cancel(&mut self) {
        if let Some(p) = self.pending.take()
            && let Some(g) = &self.gate
        {
            let _ = g.send_nowait(&json!({"op":"cancel","digest":p.digest}));
        }
    }
    fn decision(&mut self, packet: Packet) -> Result<()> {
        #[derive(serde::Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Decision {
            op: String,
            digest: String,
            approved: bool,
        }
        ensure!(packet.fds.is_empty(), "bad gate decision");
        let d: Decision = serde_json::from_value(packet.message)?;
        ensure!(
            d.op == "decision" && self.pending.as_ref().is_some_and(|p| p.digest == d.digest),
            "stale decision"
        );
        let pending = self.pending.take().unwrap();
        if !d.approved
            || Instant::now() >= pending.until
            || !self.peers.contains_key(&pending.owner)
        {
            return Ok(());
        }
        let p = self
            .providers
            .get_mut(&pending.realm)
            .context("provider gone")?;
        let offer = p.offers.remove(&pending.alias).context("offer expired")?;
        ensure!(
            serde_json::to_value(&offer)? == serde_json::to_value(&pending.offer)?,
            "offer changed"
        );
        ensure!(
            offer.action == Action::Pair || p.enrolled.as_ref() == Some(&offer.peer_digest),
            "peer changed"
        );
        p.channel
            .send_nowait(&json!({"op":"execute","request":pending.digest,"offer":offer}))?;
        if offer.action == Action::Pair {
            p.pairing = Some((pending.digest, offer.peer_digest, Instant::now() + TTL))
        }
        Ok(())
    }
    fn adapter(&mut self, r: Realm, mut packet: Packet) -> Result<()> {
        let msg: Adapter = serde_json::from_value(packet.message)?;
        ensure!(
            packet.fds.is_empty() || matches!(msg, Adapter::Window { .. }),
            "unexpected FDs"
        );
        let p = self.providers.get_mut(&r).unwrap();
        if let Adapter::Ready {
            version,
            realm,
            enrolled_peer,
            capabilities,
            state,
        } = msg
        {
            ensure!(
                p.state.is_none()
                    && version == 1
                    && !capabilities.is_empty()
                    && capabilities.iter().all(|f| f.supports(r))
                    && realm == r
                    && enrolled_peer.as_ref().is_none_or(|d| verified_digest(d)),
                "invalid provider handshake"
            );
            p.features = capabilities;
            p.enrolled = enrolled_peer;
            p.state = Some(state);
            return Ok(());
        }
        ensure!(p.state.is_some(), "missing provider handshake");
        let feature = match &msg {
            Adapter::Ready { .. } => bail!("already enrolled"),
            Adapter::Observed { .. } | Adapter::State { .. } | Adapter::Failed { .. } => {
                Feature::Schedule
            }
            Adapter::Unpaired {} | Adapter::Offer { .. } | Adapter::Paired { .. } | Adapter::Withdraw { .. } => {
                Feature::Offers
            }
            Adapter::Window { .. } | Adapter::Closed { .. } => Feature::WindowLeases,
            Adapter::Notification { .. } => Feature::Notifications,
            Adapter::Otp { .. } | Adapter::BlurOtp {} | Adapter::FocusOtp { .. } => Feature::Otp,
        };
        ensure!(
            p.features.contains(&feature),
            "unnegotiated provider capability"
        );
        match msg {
            Adapter::Observed { state } => {
                p.state = Some(state);
                p.idle = Instant::now();
            }
            Adapter::Failed { request } => {
                ensure!(
                    p.transition.as_ref().is_some_and(|t| t.0 == request),
                    "stale transition"
                );
                p.transition = None;
                p.idle = Instant::now();
            }
            Adapter::Offer { offer } => {
                offer.validate()?;
                ensure!(
                    offer.action == Action::Pair || p.enrolled.as_ref() == Some(&offer.peer_digest),
                    "unpaired offer"
                );
                ensure!(
                    p.offers.len() < 16 && !p.offers.values().any(|o| o.id == offer.id),
                    "duplicate or excess offer"
                );
                p.offers.insert(format!("o{}", nonce()?), offer);
            }
            Adapter::Withdraw { offer } => {
                p.offers.retain(|_, o| o.id != offer);
                if self
                    .pending
                    .as_ref()
                    .is_some_and(|q| q.realm == r && q.offer.id == offer)
                {
                    self.cancel()
                }
            }
            Adapter::State { request, state } => {
                ensure!(
                    p.transition
                        .as_ref()
                        .is_some_and(|(id, wanted, ttl)| id == &request
                            && *wanted == state
                            && *ttl > Instant::now()),
                    "stale transition"
                );
                p.transition = None;
                p.state = Some(state);
                p.idle = Instant::now();
            }
            Adapter::Unpaired {} => {
                ensure!(r == Realm::Phone, "invalid unlink origin");
                p.enrolled = None;
                p.offers.clear();
                p.pairing = None;
                p.notices = 0;
                self.otp = None;
                if self.pending.as_ref().is_some_and(|pending| pending.realm == r) {
                    self.cancel();
                }
            }
            Adapter::Paired {
                request,
                peer_digest,
            } => {
                ensure!(
                    p.pairing
                        .as_ref()
                        .is_some_and(|(id, target, ttl)| id == &request
                            && target == &peer_digest
                            && *ttl > Instant::now()),
                    "stale pairing"
                );
                p.enrolled = Some(peer_digest);
                p.pairing = None;
            }
            Adapter::Window { window } => {
                ensure!(
                    r == Realm::Waydroid
                        && ident(&window)
                        && packet.fds.len() == 1
                        && (p.windows.contains_key(&window) || p.windows.len() < 32),
                    "invalid window"
                );
                let fd = packet.fds.pop().unwrap();
                let info = fs::read_to_string(format!("/proc/self/fdinfo/{}", fd.as_raw_fd()))?;
                ensure!(
                    info.lines().any(|l| l.starts_with("exp_name:")),
                    "not a DMA-BUF"
                );
                p.windows.insert(window, fd);
                p.idle = Instant::now();
            }
            Adapter::Closed { window } => {
                ensure!(
                    r == Realm::Waydroid && p.windows.remove(&window).is_some(),
                    "unknown window"
                );
                p.idle = Instant::now();
            }
            Adapter::Notification { summary } => {
                ensure!(
                    (r == Realm::Phone
                        || (r == Realm::CloudAndroid && p.state == Some(State::Active)))
                        && p.enrolled.is_some()
                        && !summary.is_empty()
                        && summary.len() <= 512
                        && !summary.chars().any(char::is_control),
                    "invalid notification"
                );
                p.notices = p.notices.saturating_add(1);
                if let Some(local) = self.providers.get(&Realm::Waydroid).filter(|p| {
                    p.state == Some(State::Active) && p.features.contains(&Feature::Notifications)
                }) {
                    local
                        .channel
                        .send_nowait(&json!({"op":"notification","summary":summary}))?;
                }
            }
            Adapter::BlurOtp {} => {
                ensure!(r == Realm::Waydroid, "invalid OTP origin");
                self.otp = None;
            }
            Adapter::FocusOtp { field } => {
                ensure!(
                    r == Realm::Waydroid && p.state == Some(State::Active) && ident(&field),
                    "invalid OTP target"
                );
                let phone = self
                    .providers
                    .get(&Realm::Phone)
                    .filter(|p| p.enrolled.is_some() && p.features.contains(&Feature::Otp))
                    .context("unpaired phone")?;
                let challenge = nonce()?;
                phone
                    .channel
                    .send_nowait(&json!({"op":"otp_request","challenge":challenge}))?;
                self.otp = Some((challenge, field, Instant::now() + TTL));
            }
            Adapter::Otp { challenge, code } => {
                ensure!(
                    r == Realm::Phone
                        && p.enrolled.is_some()
                        && (4..=8).contains(&code.len())
                        && code.bytes().all(|c| c.is_ascii_digit()),
                    "invalid OTP"
                );
                ensure!(
                    self.otp
                        .as_ref()
                        .is_some_and(|(id, _, ttl)| id == &challenge && *ttl > Instant::now()),
                    "stale OTP"
                );
                let (_, field, _) = self.otp.take().unwrap();
                let local = self
                    .providers
                    .get(&Realm::Waydroid)
                    .filter(|p| {
                        p.state == Some(State::Active) && p.features.contains(&Feature::Otp)
                    })
                    .context("focus lost")?;
                local
                    .channel
                    .send_nowait(&json!({"op":"autofill","field":field,"code":code}))?;
            }
            Adapter::Ready { .. } => bail!("duplicate hello"),
        }
        Ok(())
    }
    pub fn tick(&mut self) {
        let now = Instant::now();
        for id in self.peers.keys().copied().collect::<Vec<_>>() {
            let mut peer = self.peers.remove(&id).unwrap();
            let alive = match peer.channel.recv(0) {
                Ok(Some(packet)) => {
                    let reply = self
                        .request(id, &mut peer, packet)
                        .unwrap_or_else(|_| denial());
                    peer.channel.send_nowait(&reply).is_ok()
                }
                Ok(None) => !peer.caps.is_empty() || now.duration_since(peer.created) < TTL,
                Err(_) => false,
            };
            if alive {
                self.peers.insert(id, peer);
            } else if self.pending.as_ref().is_some_and(|q| q.owner == id) {
                self.cancel()
            }
        }
        for r in Realm::ALL {
            let Some(p) = self.providers.get_mut(&r) else {
                continue;
            };
            if p.transition.as_ref().is_some_and(|t| t.2 <= now) {
                p.transition = None;
                p.idle = now
            }
            if p.pairing.as_ref().is_some_and(|t| t.2 <= now) {
                p.pairing = None
            }
            match p.channel.recv(0) {
                Ok(Some(packet)) => {
                    if self.adapter(r, packet).is_err() {
                        if let Some(p) = self.providers.get(&r) {
                            let _ = p.channel.send_nowait(&denial());
                        }
                    }
                }
                Ok(None) => {}
                Err(_) => {
                    self.providers.remove(&r);
                    if matches!(r, Realm::Waydroid | Realm::Phone) {
                        self.otp = None
                    }
                    if self.pending.as_ref().is_some_and(|q| q.realm == r) {
                        self.cancel()
                    }
                }
            }
        }
        if let Some(p) = self.providers.get(&Realm::Waydroid)
            && p.features.contains(&Feature::WindowLeases)
            && p.features.contains(&Feature::Schedule)
            && p.transition.is_none()
        {
            let wanted = match (p.state, p.windows.is_empty()) {
                (Some(State::Active), true)
                    if now.saturating_duration_since(p.idle) >= Duration::from_secs(30) =>
                {
                    Some(State::Frozen)
                }
                (Some(State::Frozen), false) => Some(State::Active),
                _ => None,
            };
            if let Some(state) = wanted {
                let _ = self.schedule(Realm::Waydroid, state);
            }
        }
        if self.otp.as_ref().is_some_and(|t| t.2 <= now) {
            self.otp = None
        }
        if self.pending.as_ref().is_some_and(|q| q.until <= now) {
            self.cancel()
        }
        if let Some(g) = &self.gate {
            match g.recv(0) {
                Ok(Some(packet)) => {
                    let _ = self.decision(packet);
                }
                Ok(None) => {}
                Err(_) => {
                    self.gate = None;
                    self.pending = None;
                }
            }
        }
    }
}
