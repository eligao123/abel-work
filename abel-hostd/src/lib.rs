//! Library surface for abel-hostd. The default feature set has zero external
//! dependencies and keeps CLI, doctor, and uninstall usable offline. The
//! `iroh-transport` feature enables the embedded iroh channel, persistent
//! identity, pairing, and framed RPC modules.

pub mod cli;
pub mod doctor;
pub mod service;
pub mod ticket;
pub mod uninstall;

#[cfg(feature = "iroh-transport")]
mod storage;

#[cfg(feature = "iroh-transport")]
pub mod identity;

#[cfg(feature = "iroh-transport")]
pub mod pairing;

#[cfg(feature = "iroh-transport")]
pub mod peers;

#[cfg(feature = "iroh-transport")]
pub mod jobs;

#[cfg(feature = "iroh-transport")]
pub mod rpc;

#[cfg(feature = "iroh-transport")]
pub mod scheduler;

#[cfg(feature = "iroh-transport")]
pub mod qr;

#[cfg(feature = "iroh-transport")]
pub mod transport;

#[cfg(feature = "iroh-transport")]
pub mod up;

#[cfg(feature = "iroh-transport")]
pub mod ext;

#[cfg(feature = "iroh-transport")]
pub mod mcp;

#[cfg(feature = "llm-proxy")]
pub mod proxy;

#[cfg(feature = "llm-proxy")]
pub mod adapter;

#[cfg(feature = "llm-proxy")]
pub mod broker;

#[cfg(feature = "agent-sandbox")]
pub mod sandbox;

#[cfg(feature = "agent-sandbox")]
pub mod agent_runner;
#[cfg(feature = "agent-sandbox")]
mod native_agent;
#[cfg(feature = "agent-sandbox")]
pub mod planner;
#[cfg(feature = "agent-sandbox")]
pub mod provider_vault;

pub fn version() -> &'static str {
    match option_env!("ABEL_HOSTD_VERSION") {
        Some(value) if !value.trim().is_empty() => value,
        _ => env!("CARGO_PKG_VERSION"),
    }
}

#[cfg(feature = "iroh-transport")]
pub mod supervisor;
