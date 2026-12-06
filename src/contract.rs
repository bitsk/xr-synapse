// SPDX-License-Identifier: GPL-3.0-or-later
use anyhow::{Result, ensure};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

#[derive(Debug, Clone, Copy, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Realm {
    Waydroid,
    Phone,
    CloudAndroid,
    Windows,
    Macos,
}
impl Realm {
    pub const ALL: [Self; 5] = [
        Self::Waydroid,
        Self::Phone,
        Self::CloudAndroid,
        Self::Windows,
        Self::Macos,
    ];
}
#[derive(Debug, Clone, Copy, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Capability {
    Status,
    Schedule,
    RequestGate,
    OpenApp,
}
#[derive(Debug, Clone, Copy, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum State {
    Idle,
    Active,
    Frozen,
}
#[derive(Debug, Clone, Copy, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Action {
    Pair,
    SendFile,
    Microphone,
    Clipboard,
}
#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum Request {
    Hello {
        version: u32,
        capabilities: BTreeSet<Capability>,
    },
    Status {},
    OpenApp {
        app: String,
    },
    Schedule {
        realm: Realm,
        state: State,
    },
    RequestGate {
        realm: Realm,
        offer: String,
    },
}
#[derive(Debug, Serialize, Deserialize, Clone)]
#[serde(deny_unknown_fields)]
pub struct Offer {
    pub id: String,
    pub action: Action,
    pub resource: String,
    pub destination: String,
    // Immutable provider object version and enrolled or proposed peer identity.
    pub resource_digest: String,
    pub peer_digest: String,
}
pub fn ident(value: &str) -> bool {
    (1..=64).contains(&value.len())
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"-_.".contains(&c))
}
impl Offer {
    pub fn validate(&self) -> Result<()> {
        ensure!(ident(&self.id), "invalid offer");
        for label in [&self.resource, &self.destination] {
            ensure!(
                (1..=14).contains(&label.chars().count())
                    && label
                        .chars()
                        .all(|c| c.is_alphanumeric() || " ._-".contains(c)),
                "invalid label"
            );
        }
        for digest in [&self.resource_digest, &self.peer_digest] {
            ensure!(
                digest.len() == 64 && digest.bytes().all(|c| c.is_ascii_hexdigit()),
                "invalid digest"
            );
        }
        Ok(())
    }
}
#[derive(Debug, Clone, Copy, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Feature {
    Schedule,
    Offers,
    WindowLeases,
    Launch,
    Notifications,
    Otp,
}
impl Feature {
    pub fn supports(self, realm: Realm) -> bool {
        match self {
            Self::Schedule | Self::Offers => true,
            Self::WindowLeases => realm == Realm::Waydroid,
            Self::Launch => realm == Realm::CloudAndroid,
            Self::Notifications => {
                matches!(realm, Realm::CloudAndroid | Realm::Waydroid | Realm::Phone)
            }
            Self::Otp => matches!(realm, Realm::Waydroid | Realm::Phone),
        }
    }
}

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum Adapter {
    Ready {
        version: u32,
        realm: Realm,
        enrolled_peer: Option<String>,
        capabilities: BTreeSet<Feature>,
        state: State,
    },
    State {
        request: String,
        state: State,
    },
    Observed {
        state: State,
    },
    Failed {
        request: String,
    },
    Paired {
        request: String,
        peer_digest: String,
    },
    Offer {
        offer: Offer,
    },
    Unpaired {},
    Withdraw {
        offer: String,
    },
    // The trusted Waydroid adapter publishes one owned DMA-BUF lease per mapped
    // window; presentation and its fences stay with the Wayland producer.
    Window {
        window: String,
    },
    Closed {
        window: String,
    },
    Notification {
        summary: String,
    },
    BlurOtp {},
    FocusOtp {
        field: String,
    },
    Otp {
        challenge: String,
        code: String,
    },
}
