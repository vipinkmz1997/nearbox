# Android signing key (optional, recommended)

Android only installs an update over an existing app if both are signed with the same key.

Until you add a key, every CI build signs `Nearbox.apk` with a **new one-off key**. That works
for testing, but to install a newer build you first uninstall the old one (this clears the
app's settings and trusted devices; received files stay in Downloads/Nearbox).

To make updates install in place, add your own key once (about 2 minutes, on your PC):

1. Create a keystore (needs a JDK, for example from Android Studio):

   ```sh
   keytool -genkeypair -keystore nearbox.jks -alias nearbox -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA -validity 10000 -dname "CN=Nearbox"
   ```

   Choose a password when asked. Keep `nearbox.jks` and the password somewhere safe and
   never commit them.

2. Turn it into text: `base64 -w0 nearbox.jks > nearbox.jks.txt` (PowerShell:
   `[Convert]::ToBase64String([IO.File]::ReadAllBytes("nearbox.jks")) > nearbox.jks.txt`).

3. On GitHub: repository **Settings → Secrets and variables → Actions → New repository secret**:
   - `NEARBOX_KEYSTORE_B64` = contents of `nearbox.jks.txt`
   - `NEARBOX_KEYSTORE_PASSWORD` = the password

The next build uses it automatically. Uninstall the one-off-key build once; from then on,
updates install over the top.
