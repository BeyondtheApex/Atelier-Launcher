# Atelier Launcher 发布流程

[Atelier Android](../.github/workflows/android-release.yml) 支持两种运行方式。手动在分支上运行会生成测试用的 APK，使用构建机的调试签名。推送 `vX.Y.Z` 标签或在该标签上手动运行时，工作流会使用正式签名并发布 GitHub Release。

## 准备版本

1. 核对默认主题子模块，确认源码和素材符合分发要求。版本取自其 `pubspec.yaml` 的 `version: X.Y.Z+N`。升级时增加 Android 版本号 N，提交主题后在宿主仓库提交子模块指针。
2. 从 Actions 的 Atelier Android 页面在 main 运行一次，检查两种架构的编译与配对校验。
3. 对通过校验的宿主提交打签名标签，例如 `git tag -s v0.1.0 -m "Atelier 0.1.0"`，再运行 `git push origin v0.1.0`。标签版本和清单不一致时构建会停止。

## 签名与分发

编译任务只读，执行 `:app:verifyLauncherApk` 校验 APK、ABI、编译输入、权限和配对签名。独立发布任务从构建产物取出四个 APK，无需检出源码。它使用 Android 的 apksigner 重新签名并核对证书、包名、版本和架构，最后发布 APK 和 SHA256SUMS.txt。安装主包与 Runner 时请选择相同的版本和架构。

正式密钥只存入 GitHub 的 `atelier-release` 环境，部署规则只允许 `v*` 标签。环境密钥为 `ATELIER_KEYSTORE_BASE64`（PKCS#12 文件的 Base64）和 `ATELIER_KEYSTORE_PASSWORD`（密钥库及私钥的共同密码），别名为 `atelier`。私钥与密码须另外安全备份。不要把它们、调试签名或临时构建产物当作发行版发布。

正式证书 SHA-256

```text
BE:2D:1E:15:7D:B7:56:B5:58:CA:93:87:A9:CA:91:14:65:C4:AD:F4:0B:59:2E:87:B0:D4:B6:BF:F4:A4:98:E3
```

## English

Run **Atelier Android** on a branch to verify the build without release credentials. For a release, increase the version and Android version code in the pinned theme’s `pubspec.yaml`, commit the submodule update, then push a signed `vX.Y.Z` tag matching the version before `+N`. A manual run on a release tag also publishes.

The build job checks both APK pairs. The release job uses the tag-only `atelier-release` environment, signs both pairs with the same key and checks the certificate fingerprint above, application IDs, version and ABI before publishing the four APKs and SHA-256 checksums. Keep a secure backup of the PKCS#12 keystore and password. Branch artifacts are signed with an ephemeral debug key and cannot update a release installation.
