# Third-party notices

## ONNX Runtime C API header

- File: `third_party/onnxruntime_c_api.h`
- Source: Microsoft ONNX Runtime (https://github.com/microsoft/onnxruntime)
- Copyright (c) Microsoft Corporation. All rights reserved.
- License: MIT

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

## Local compatibility companion headers

`onnxruntime_error_code.h` and `onnxruntime_ep_c_api.h` beside this file are
minimal local compatibility headers required to compile
`onnxruntime_c_api.h` offline (the local header snapshot did not include the
two companion files). They contain no additional third-party code beyond the
public ONNX Runtime C API enum definitions under the same MIT License.
