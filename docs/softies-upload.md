# Copying new builds to the softies repo

Every successful build on `main` puts the newest installer and APK in `downloads/`. Right after
that, the **Copy the builds to softies** job copies the same two files into
[vipinkmz1997/softies](https://github.com/vipinkmz1997/softies):

- `windows/Nearbox-Setup-<version>.exe`
- `android/Nearbox-<version>.apk`

Older Nearbox builds in those folders are replaced. Other apps' files are never touched. Builds
from other branches never go there. The script is `tools/softies/copy-to-softies.sh`.

## One-time setup: the SOFTIES_TOKEN secret

The build can write to its own repo, but not to softies, so it needs a token for that. Until the
secret exists the job only prints a notice and the build stays green.

1. On GitHub, click your profile picture, then **Settings > Developer settings > Personal access
   tokens > Fine-grained tokens > Generate new token**.
2. **Token name:** `nearbox to softies`. **Expiration:** pick how long it should last (for
   example 1 year). When it runs out, the job fails with a message saying so; make a new one the
   same way and replace the secret.
3. **Repository access:** **Only select repositories**, then pick **softies**.
4. **Permissions > Repository permissions > Contents:** **Read and write**. Leave everything else
   as it is.
5. Press **Generate token** and copy it (GitHub shows it only once).
6. Open the nearbox repo's **Settings > Secrets and variables > Actions > New repository secret**.
   **Name:** `SOFTIES_TOKEN`. **Secret:** paste the token. Press **Add secret**.

That's all. The next build on `main` copies its files to softies. To copy the current build right
away, open **Actions > build > Run workflow**, pick `main` and press **Run workflow**.

Keep the token private: don't paste it anywhere else or commit it.
