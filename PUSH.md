# 推送到 GitHub

本压缩包内是一个已 `git init` 且含一次提交的完整仓库（分支 `main`，提交 `5a8bcce`）。解压后执行：

```bash
cd github-push
git remote add origin https://github.com/<用户名>/<仓库名>.git
git push -u origin main
```

带凭据的一次性写法（不写入 `.git/config`，命令历史里会留下 token，注意清理）：

```bash
git push https://<用户名>:<PAT>@github.com/<用户名>/<仓库名>.git main
```

若远端已有内容且非本仓库历史：

```bash
git remote add origin <仓库地址>
git fetch origin
git push -u origin main --force   # 会覆盖远端，确认无误再用
```

## 注意

- 认证必需：GitHub 已不支持密码推送，请提供有 `repo` 权限的 Personal Access Token，或配置 SSH key
- **签名密钥 `liverec.keystore` 未入库**（`.gitignore` 已排除 `*.keystore`、`*.jks`、`*.pk8`、`*.pem`）。若公开仓库，切勿补交；换证书会导致已安装应用无法覆盖升级
- `CHANGELOG.md` 中含历史签名证书指纹（公开信息，无风险）
- 仓库内 APK 为 debug 签名成品，供直接安装使用

## 提交内容

39 个文件、4157 行：v1.7 全部源码（11 个 Java 类、布局与多尺寸/深浅色资源）、`README.md`、`CHANGELOG.md`、`LICENSE` (MIT)、`.gitignore`、已签名 `m3u8录制-v1.7.apk`。
