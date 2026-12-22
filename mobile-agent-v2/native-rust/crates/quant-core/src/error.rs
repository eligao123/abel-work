use thiserror::Error;

/// Sanitized, cross-FFI error type for the deterministic quant engine.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum QuantEngineError {
    #[error("invalid argument: {0}")]
    InvalidArgument(String),

    #[error("invalid dataset id: {0}")]
    InvalidDatasetId(String),

    #[error("path traversal denied")]
    PathTraversalDenied,

    #[error("io error: {0}")]
    IoError(String),

    #[error("file too large: {actual} bytes exceeds limit {max} bytes")]
    FileTooLarge { actual: u64, max: u64 },

    #[error("corrupt mkb header or payload: {0}")]
    CorruptMkbHeader(String),

    #[error("crc32 mismatch: expected 0x{expected:08x}, got 0x{actual:08x}")]
    Crc32Mismatch { expected: u32, actual: u32 },

    #[error("symbol not found: {0}")]
    SymbolNotFound(String),

    #[error("insufficient data: required {required}, actual {actual}")]
    InsufficientData { required: usize, actual: usize },

    #[error("sandbox op limit exceeded (limit={limit})")]
    OpLimitExceeded { limit: u64 },

    #[error("sandbox syntax error: {0}")]
    SandboxSyntaxError(String),

    #[error("sandbox resource limit exceeded: {0}")]
    SandboxResourceLimit(String),

    #[error("sandbox runtime error: {0}")]
    SandboxRuntimeError(String),

    #[error("numeric overflow: {0}")]
    NumericOverflow(String),

    #[error("internal cache lock poisoned")]
    LockPoisoned,
}
