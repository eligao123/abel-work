/*
 * Minimal compatibility header for third_party/onnxruntime_c_api.h.
 *
 * The local ONNX Runtime header snapshot only contained onnxruntime_c_api.h;
 * this companion supplies the OrtErrorCode enum type required by the main
 * header. Values follow the public ONNX Runtime C API (MIT License,
 * Copyright (c) Microsoft Corporation). Only the enum type is referenced by
 * our shim; no error-code constants are used at runtime.
 */
#pragma once

typedef enum OrtErrorCode {
  ORT_OK = 0,
  ORT_FAIL = 1,
  ORT_INVALID_ARGUMENT = 2,
  ORT_NO_SUCHFILE = 3,
  ORT_NO_MODEL = 4,
  ORT_ENGINE_ERROR = 5,
  ORT_RUNTIME_EXCEPTION = 6,
  ORT_INVALID_PROTOBUF = 7,
  ORT_MODEL_LOADED = 8,
  ORT_NOT_IMPLEMENTED = 9,
  ORT_INVALID_GRAPH = 10,
  ORT_EP_FAIL = 11,
  ORT_MODEL_LOAD_CANCELED = 12,
  ORT_MODEL_REQUIRES_COMPILATION = 13,
  ORT_NOT_FOUND = 14,
  ORT_INVALID_GRAPH_OPTIMIZATION_LEVEL = 15,
  ORT_INVALID_DATA = 16,
  ORT_INVALID_CONFIGURATION = 17
} OrtErrorCode;
