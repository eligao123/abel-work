//! Native client bridge for the Abel tunnel protocol.
//!
//! The crate builds on every platform with zero runtime setup and exposes a
//! small JNI surface for Android. All state is kept behind an `i64` handle so
//! no raw pointer is ever shared with the JVM.

pub mod client;
pub mod identity;
pub mod protocol;

mod jni_api;
