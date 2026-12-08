TKLiveTrans v0.4.0-gemini-live 升级补丁使用说明
==============================================

1. 解压本压缩包，将里面的 `app/` 目录直接覆盖到你本地的 `TKLiveTrans` 仓库根目录。
2. 检查 `app/src/main/AndroidManifest.xml` 的 `<application>` 节点，确保已包含：
   android:icon="@mipmap/ic_launcher"
   android:roundIcon="@mipmap/ic_launcher_round"
3. 在仓库根目录执行：
   git add .
   git commit -m "Upgrade to Gemini 4 Live + Cyber UI + New Icon"
   git push
4. 推送后，GitHub Actions (.github/workflows/build-apk.yml) 会自动编译生成新 APK，直接到仓库 Actions 页面下载安装即可。
