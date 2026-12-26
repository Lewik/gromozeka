# Third-Party Notices

## RE2/J

Gromozeka uses unmodified `com.google.re2j:re2j` version 1.8 for linear-time
regular-expression matching in agent-session discovery.

Source and license: https://raw.githubusercontent.com/google/re2j/re2j-1.8/LICENSE

This is a work derived from Russ Cox's RE2 in Go, whose license
http://golang.org/LICENSE is as follows:

Copyright (c) 2009 The Go Authors. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

   * Redistributions of source code must retain the above copyright
     notice, this list of conditions and the following disclaimer.

   * Redistributions in binary form must reproduce the above copyright
     notice, this list of conditions and the following disclaimer in
     the documentation and/or other materials provided with the
     distribution.

   * Neither the name of Google Inc. nor the names of its contributors
     may be used to endorse or promote products derived from this
     software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

## OptimumCode JSON Schema Validator

Gromozeka distributes the unmodified `io.github.optimumcode:json-schema-validator`
library, version 0.5.5, under the MIT License.

Copyright (c) 2023 Oleg Smirnov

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

Source and license:

- https://github.com/OptimumCode/json-schema-validator/tree/9bf38a03f3867a33e793e880ffba31e65c3c1ba9
- https://github.com/OptimumCode/json-schema-validator/blob/9bf38a03f3867a33e793e880ffba31e65c3c1ba9/LICENSE

## Material Symbols

Gromozeka includes modified Android vector resources from Google Material
Symbols. Material Symbols are licensed under the Apache License 2.0.

Copyright Google LLC.

Source and license information are available from:

- https://github.com/google/material-design-icons/tree/e083cc60a0828fdd3b404cea0cb8a5b900e9c23e
- https://github.com/google/material-design-icons/blob/e083cc60a0828fdd3b404cea0cb8a5b900e9c23e/LICENSE

## WinToast

The Windows client includes portions of WinToast to deliver native Windows
notifications. WinToast is licensed under the MIT License.

Copyright (C) 2016-2023 WinToast v1.3.0 - Mohammed Boujemaoui
<mohabouje@gmail.com>

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
of the Software, and to permit persons to whom the Software is furnished to do
so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

Source and license information are available from:

- https://github.com/mohabouje/WinToast

## GitHub Copilot SDK

Gromozeka distributes the unmodified GitHub Copilot SDK for Java. The SDK is
licensed under the MIT License. GitHub Copilot CLI and the GitHub Copilot
service are separately installed, authenticated, and licensed; they are not
included in Gromozeka distributions.

Copyright GitHub, Inc.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
of the Software, and to permit persons to whom the Software is furnished to do
so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

Source and license information for the distributed SDK are available from:

- https://github.com/github/copilot-sdk

## Eclipse Temurin

Gromozeka self-contained distributions include an unmodified Eclipse Temurin
21 JRE. OpenJDK code is licensed under GNU GPL version 2 with the Classpath
Exception and Assembly Exception. The complete runtime legal tree is preserved
under `runtime/java`. Release identity, source, and license information are
available from:

- https://adoptium.net/temurin/releases/
- https://github.com/adoptium/temurin21-binaries
- https://openjdk.org/legal/

## Node.js

Gromozeka Worker distributions include an unmodified official Node.js binary.
Node.js is licensed under the MIT License and includes components under the
additional licenses collected in its distribution. The complete upstream
`LICENSE` is preserved under `runtime/node/LICENSE`. Source and license
information are available from:

- https://nodejs.org/dist/
- https://github.com/nodejs/node
- https://github.com/nodejs/node/blob/main/LICENSE

## CPython and Code Mode packages

Desktop Worker distributions include CPython 3.14.10 from the unmodified
`python-build-standalone` release `20261124`, plus the following unmodified
pure-Python packages. Server distributions do not include this runtime.

| Package | Version | License |
| --- | --- | --- |
| HTTPX | 0.28.1 | BSD-3-Clause |
| HTTP Core | 1.0.9 | BSD-3-Clause |
| AnyIO | 4.16.0 | MIT |
| certifi | 2026.10.23 | MPL-2.0 |
| idna | 3.20 | BSD-3-Clause |
| h11 | 0.16.0 | MIT |
| typing_extensions | 4.16.0 | PSF-2.0 |

CPython's license, history and native dependency licenses are preserved under
`runtime/python/legal/python-build-standalone/licenses`. The adjacent `PYTHON.json`
identifies the selected native build and its component license references.
Python also retains the license files shipped in the install archive. Each wheel's
complete license text and metadata are retained in its `*.dist-info` directory
under the runtime's `site-packages`; certifi's source-form files and CA bundle
remain under MPL-2.0, not Gromozeka's license. The complete artifact URLs, versions
and SHA-256 values are in `runtime/python/legal/python-runtime-lock.json`.

Source and license information:

- https://www.python.org/downloads/release/python-31410/
- https://github.com/astral-sh/python-build-standalone/releases/tag/20261124
- https://pypi.org/project/httpx/0.28.1/
- https://pypi.org/project/httpcore/1.0.9/
- https://pypi.org/project/anyio/4.16.0/
- https://pypi.org/project/certifi/2026.10.23/
- https://pypi.org/project/idna/3.20/
- https://pypi.org/project/h11/0.16.0/
- https://pypi.org/project/typing-extensions/4.16.0/

The Windows Python distribution includes Microsoft's `vcruntime140.dll` and
`vcruntime140_1.dll`. Their additional Windows redistribution conditions are
preserved in `runtime/python/LICENSE.txt`. These files are redistributed unchanged
as part of Windows Python, not as a separate general-purpose VC Runtime package.
Users and further distributors must comply with those conditions, including the
requirement for downstream agreement. Microsoft's components retain their own
terms; Gromozeka's license does not relicense them.

See [CPython's Windows conditions](https://github.com/python/cpython/blob/v3.14.10/PC/crtlicense.txt)
and section 4, Third Party Distribution, of the
[Microsoft terms](https://visualstudio.microsoft.com/license-terms/vs2022-ga-community/).

## Java Native Access

Gromozeka uses the unmodified `net.java.dev.jna:jna` and `jna-platform` libraries
for native operating-system capabilities and Windows service integration.
JNA is distributed under the Apache License 2.0
option offered by its dual-license terms. Source and license texts for the
distributed `5.19.1` artifacts are available from:

- https://github.com/java-native-access/jna/tree/5.19.1
- https://www.apache.org/licenses/LICENSE-2.0.txt

## QRose

Gromozeka distributes the unmodified `io.github.alexzhirkevich:qrose` library
for QR code rendering. QRose is licensed under the MIT License.

Copyright (c) 2023 Alexander Zhirkevich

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

Source and license information for the distributed `1.1.2` artifact are
available from:

- https://github.com/alexzhirkevich/qrose/tree/1.1.2

## Unicode Character Database

Entity lookup keys use the default case-folding data and whitespace properties
from Unicode 17.0.0. The generated case-folding table is based on
[CaseFolding.txt](https://www.unicode.org/Public/17.0.0/ucd/CaseFolding.txt),
and the whitespace definition follows
[PropList.txt](https://www.unicode.org/Public/17.0.0/ucd/PropList.txt).

UNICODE LICENSE V3

COPYRIGHT AND PERMISSION NOTICE

Copyright © 1991-2026 Unicode, Inc.

NOTICE TO USER: Carefully read the following legal agreement. BY
DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING DATA FILES, AND/OR
SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE
TERMS AND CONDITIONS OF THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT
DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.

Permission is hereby granted, free of charge, to any person obtaining a
copy of data files and any associated documentation (the "Data Files") or
software and any associated documentation (the "Software") to deal in the
Data Files or Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, and/or sell
copies of the Data Files or Software, and to permit persons to whom the
Data Files or Software are furnished to do so, provided that either (a)
this copyright and permission notice appear with all copies of the Data
Files or Software, or (b) this copyright and permission notice appear in
associated Documentation.

THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
THIRD PARTY RIGHTS.

IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS INCLUDED IN THIS NOTICE
BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT OR CONSEQUENTIAL DAMAGES,
OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS,
WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION,
ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THE DATA
FILES OR SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall
not be used in advertising or otherwise to promote the sale, use or other
dealings in these Data Files or Software without prior written
authorization of the copyright holder.
