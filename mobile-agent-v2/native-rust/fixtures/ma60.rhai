// Standard MA60 defense signal script for Mars Quant Engine.
// Returns true (signal = 1.0) when the latest valid close is strictly above MA60.
if bar_count() < 60 {
    false
} else {
    last_close() > ma(60)
}
