/*
 * Minimal compatibility header for third_party/onnxruntime_c_api.h.
 *
 * The embedding prototype uses only the core CPU C API and does not require
 * the execution-provider extension API. This empty include guard satisfies
 * the trailing include in the main header without downloading the full SDK.
 */
#pragma once
