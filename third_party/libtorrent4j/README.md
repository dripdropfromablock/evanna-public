# Android libtorrent4j

Evanna uses the Java binding `org.libtorrent4j:libtorrent4j:2.1.0-39` and packages the Android JNI libraries here. These libraries use thread-enabled OpenSSL. Their SHA-256 hashes are in [SHA256SUMS](SHA256SUMS).

- [libtorrent4j source](https://github.com/aldenml/libtorrent4j/tree/da7d2403f06a0939bc2c51a88e67a6c4a85512ef), MIT
- [libtorrent source](https://github.com/arvidn/libtorrent/tree/24a3adf35d3e689bde700371337aad61b160bafa), BSD-3-Clause
- [Boost 1.90.0](https://github.com/boostorg/boost/tree/boost-1.90.0), BSL-1.0
- [OpenSSL 3.5.9](https://github.com/openssl/openssl/tree/openssl-3.5.9), Apache-2.0

## Rebuild

The ARM64, ARMv7 and x86-64 libraries match the [pinned Orbis checksum list](https://github.com/shibicb72-design/Orbis/blob/b205c1a5d82eacf4baba8af89376fd9d2fc084c7/native/libtorrent4j/CHECKSUMS.sha256). The [Orbis Linux build recipe](https://github.com/shibicb72-design/Orbis/tree/b205c1a5d82eacf4baba8af89376fd9d2fc084c7/native/libtorrent4j) pins all inputs, including Android NDK r29. Run `build.sh <abi> <empty-work-dir>` alongside its `build.env`. The output is `<empty-work-dir>/out/libtorrent4j.so`.

For x86, add this case before the unsupported ABI branch of the same recipe. The [pinned upstream Android workflow](https://github.com/aldenml/libtorrent4j/blob/da7d2403f06a0939bc2c51a88e67a6c4a85512ef/.github/workflows/android.yml) supplies the x86 Boost.Build configuration. Keeping the Orbis OpenSSL options enables thread support.

```bash
  x86)
    CLANG_PREFIX=i686-linux-android28
    OPENSSL_TARGET=linux-elf
    OPENSSL_ABI_OPTS=""
    USER_CONFIG=config/android-x86-config.jam
    TOOLSET=clang-x86
    STRIP_OPTS="--strip-unneeded -x -g"
    OPENSSL_LIB64_MOVE=no
    ;;
```

From this directory, run `sha256sum -c SHA256SUMS` after replacing the binaries. The APK bundles the licenses in `assets/licenses/native-acquisition.txt`.
