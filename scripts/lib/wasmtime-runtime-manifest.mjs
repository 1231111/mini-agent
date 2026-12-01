/** Release identities reviewed against official artifacts. Null pins deliberately fail closed. */
export const WASMTIME_VERSION = '51.0.0';
export const WASI_PYTHON_VERSION = '3.12.0';

const python = Object.freeze({
  url: 'https://github.com/vmware-labs/webassembly-language-runtimes/releases/download/python%2F3.12.0%2B20231211-040d5a6/python-3.12.0.wasm',
  sha256: 'e5dc5a398b07b54ea8fdb503bf68fb583d533f10ec3f930963e02b9505f7a763',
  maximumBytes: 32 * 1024 * 1024
});

export const WASMTIME_RUNTIME_MANIFEST = Object.freeze({
  win32: Object.freeze({
    x64: Object.freeze({
      archiveUrl: 'https://github.com/bytecodealliance/wasmtime/releases/download/v51.0.0/wasmtime-v51.0.0-x86_64-windows-c-api.zip',
      archiveSha256: '223aa083396c4501783e0013237620bc62afb37e0c695f7deea727123d649e2c',
      archiveFormat: 'zip',
      archiveMaximumBytes: 32 * 1024 * 1024,
      libraryPath: 'wasmtime-v51.0.0-x86_64-windows-c-api/lib/wasmtime.dll',
      librarySha256: 'f16bb1d2d866d927d62f39fc316a74eb1fbc16be6e203436872e99b30c57ab56',
      libraryMaximumBytes: 24 * 1024 * 1024,
      wasmtimeLicensePath: 'wasmtime-v51.0.0-x86_64-windows-c-api/LICENSE',
      wasmtimeLicenseSha256: '268872b9816f90fd8e85db5a28d33f8150ebb8dd016653fb39ef1f94f2686bc5'
    })
  }),
  linux: Object.freeze({
    x64: Object.freeze({
      archiveUrl: 'https://github.com/bytecodealliance/wasmtime/releases/download/v51.0.0/wasmtime-v51.0.0-x86_64-linux-c-api.tar.xz',
      archiveSha256: '515694e57d8b376f536280a7343a69b976e83d1ce6fb57bdb87c658b18b356d3',
      archiveFormat: 'tar.xz', archiveMaximumBytes: 24 * 1024 * 1024,
      libraryPath: 'wasmtime-v51.0.0-x86_64-linux-c-api/lib/libwasmtime.so',
      librarySha256: 'e3b6f82a76730979875b0c336e573583e1bd9deb052ac44be771e19b1dc51e00',
      libraryMaximumBytes: 32 * 1024 * 1024,
      wasmtimeLicensePath: 'wasmtime-v51.0.0-x86_64-linux-c-api/LICENSE',
      wasmtimeLicenseSha256: '268872b9816f90fd8e85db5a28d33f8150ebb8dd016653fb39ef1f94f2686bc5'
    }),
    arm64: Object.freeze({
      archiveUrl: 'https://github.com/bytecodealliance/wasmtime/releases/download/v51.0.0/wasmtime-v51.0.0-aarch64-linux-c-api.tar.xz',
      archiveSha256: 'd18377afebb814a356119bb1b4de6b9aac7fec3151bf3d7ba112532c58b1506c',
      archiveFormat: 'tar.xz', archiveMaximumBytes: 24 * 1024 * 1024,
      libraryPath: 'wasmtime-v51.0.0-aarch64-linux-c-api/lib/libwasmtime.so',
      librarySha256: 'ed81f5ae191b0215640b9ea6df1ea16205240e70f2c238333065badca78cd3c2',
      libraryMaximumBytes: 32 * 1024 * 1024,
      wasmtimeLicensePath: 'wasmtime-v51.0.0-aarch64-linux-c-api/LICENSE',
      wasmtimeLicenseSha256: '268872b9816f90fd8e85db5a28d33f8150ebb8dd016653fb39ef1f94f2686bc5'
    })
  }),
  darwin: Object.freeze({
    x64: Object.freeze({
      archiveUrl: 'https://github.com/bytecodealliance/wasmtime/releases/download/v51.0.0/wasmtime-v51.0.0-x86_64-macos-c-api.tar.xz',
      archiveSha256: '76bee3c784e37a69b6bc5502846bab05ffdae2a2931f5741c98caa2a2961eb48',
      archiveFormat: 'tar.xz', archiveMaximumBytes: 24 * 1024 * 1024,
      libraryPath: 'wasmtime-v51.0.0-x86_64-macos-c-api/lib/libwasmtime.dylib',
      librarySha256: 'fb86673b93e96b16402b2172153edb573e53802295245ed068e7875199d8fe3b',
      libraryMaximumBytes: 32 * 1024 * 1024,
      wasmtimeLicensePath: 'wasmtime-v51.0.0-x86_64-macos-c-api/LICENSE',
      wasmtimeLicenseSha256: '268872b9816f90fd8e85db5a28d33f8150ebb8dd016653fb39ef1f94f2686bc5'
    }),
    arm64: Object.freeze({
      archiveUrl: 'https://github.com/bytecodealliance/wasmtime/releases/download/v51.0.0/wasmtime-v51.0.0-aarch64-macos-c-api.tar.xz',
      archiveSha256: '2965f060948d38c635580a4a36b58947069d07109c82fcc871a3dc9abf542438',
      archiveFormat: 'tar.xz', archiveMaximumBytes: 24 * 1024 * 1024,
      libraryPath: 'wasmtime-v51.0.0-aarch64-macos-c-api/lib/libwasmtime.dylib',
      librarySha256: '630a2ffb03cd3b07b9a7f0056b338c08d588e5afc4fdf91cee6ee61fd4a33aa7',
      libraryMaximumBytes: 32 * 1024 * 1024,
      wasmtimeLicensePath: 'wasmtime-v51.0.0-aarch64-macos-c-api/LICENSE',
      wasmtimeLicenseSha256: '268872b9816f90fd8e85db5a28d33f8150ebb8dd016653fb39ef1f94f2686bc5'
    })
  })
});

export const WASI_PYTHON_ARTIFACT = python;
