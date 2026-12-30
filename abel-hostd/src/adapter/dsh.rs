//! DSH backend stub. DSH execution is deliberately unsupported in M2-B and
//! fails closed with the structured `AdapterError::UnsupportedBackend("dsh")`
//! error (`ADAPTER_UNSUPPORTED_BACKEND`).

use super::{
    AdapterError, AdapterEvent, AdapterLaunchRequest, AdapterLaunchSpec, BackendAdapter,
    BackendKind,
};

#[derive(Debug, Clone, Copy, Default)]
pub struct DshAdapter;

impl DshAdapter {
    pub fn new() -> Self {
        Self
    }

    /// Single structured unsupported error shared by every DSH entry point.
    pub fn unsupported_error() -> AdapterError {
        AdapterError::UnsupportedBackend("dsh")
    }
}

impl BackendAdapter for DshAdapter {
    fn kind(&self) -> BackendKind {
        BackendKind::Dsh
    }

    fn build_launch_spec(
        &self,
        _request: &AdapterLaunchRequest,
    ) -> Result<AdapterLaunchSpec, AdapterError> {
        Err(Self::unsupported_error())
    }

    fn parse_event_line(&self, line: &str) -> AdapterEvent {
        if line.trim().is_empty() {
            AdapterEvent::RawIgnored
        } else {
            let error = Self::unsupported_error();
            AdapterEvent::Error {
                message: format!("{}: {error}", error.code()),
            }
        }
    }
}