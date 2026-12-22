//! abel-hostd binary entry point. All CLI parsing and execution lives in the
//! library `cli` module so integration tests can exercise shared protocol code.

use std::process::ExitCode;

fn main() -> ExitCode {
    abel_hostd::cli::main_entry()
}
