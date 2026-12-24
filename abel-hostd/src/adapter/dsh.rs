//! DSH backend stub. DSH execution is deliberately unsupported in M2-B and
//! fails closed with `AdapterError::UnsupportedBackend("dsh")`.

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
}

impl BackendAdapter for DshAdapter {
    fn kind(&self) -> BackendKind {
        BackendKind::Dsh
    }

    fn build_launch_spec(
        &self,
        _request: &AdapterLaunchRequest,
    ) -> Result<AdapterLaunchSpec, AdapterError> {
        Err(AdapterError::UnsupportedBackend("dsh"))
    }

    fn parse_event_line(&self, line: &str) -> AdapterEvent {
        if line.trim().is_empty() {
            AdapterEvent::RawIgnored
        } else {
            AdapterEvent::Error {
                message: "dsh backend unsupported".to_string(),
            }
        }
    }
}
