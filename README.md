# Codzee for JetBrains IDEs

Review your changes with [Codzee](https://www.codzee.io) before you push, in IntelliJ IDEA, PyCharm, WebStorm, PhpStorm, GoLand, Rider and the other JetBrains IDEs.

Click **Review my changes** and Codzee's AI code review looks at the changes on your computer, the same way it reviews your pull requests. The findings show up on their lines in the editor and in the Codzee window. When a finding comes with a suggested change, **Apply fix** puts it into the file.

Nothing runs on commit or push. A review only starts when you ask for one.

## Signing in

1. Open the **Codzee** window on the right, or **Tools > Codzee > Open Codzee**, and click **Sign in**.
2. Your browser opens the Codzee website. Check that it shows the same code as the IDE.
3. Click **Connect**. The IDE signs in by itself; there is nothing to paste.

Only connect if you started the sign-in yourself. Codzee will never send you a sign-in link or code.

## What to review

- **All changes** (the default): everything since your branch left the default branch, committed or not.
- **Committed changes**: the commits on your branch.
- **Uncommitted changes**: staged, unstaged and new files since your last commit.

The choice is remembered for each repository. Open files are saved first, so what you see is what is reviewed.

## Findings and fixes

Each finding is critical, major or minor. Click one to open the file at that line and read the full explanation.

**Apply fix** is there when Codzee suggested a change. You can also press **Alt+Enter** (**Option+Enter** on macOS) on the highlighted lines and choose **Apply Codzee fix**. Undo takes it back.

If you change a file after the review, its findings are marked "May be out of date" and leave the editor, so they never point at the wrong line. A fix is only applied while its lines still read as they did when they were reviewed.

## Limits

Editor reviews are counted per developer per calendar month, together with your reviews in other editors. The window shows how many you have left and when they reset. Reviewing the same changes again gives you the earlier review and uses none.

## Privacy

To review your changes, the plugin sends Codzee:

- your changes (the diff)
- the full contents of the changed files, including new files git doesn't track yet
- your repository's remote address, without any user name, password or token

It asks before it sends anything for the first time. Files that look like they hold secrets, such as `.env`, `*.pem` or `id_rsa`, are never sent, and the window names the ones it left out. Binary files, symbolic links and submodules are never sent either.

Codzee and its AI provider use what is sent to run the review. The plugin talks only to Codzee and collects no telemetry.

Your sign-in is kept in the IDE's password storage. The project's workspace file keeps only the last review's ID, its scope and time, and hashes that recognise the same changes again: never code or findings. **Sign Out** ends the sign-in on Codzee's side too, and you can end any sign-in on the website under Settings > Your account > Editors.

- [Privacy policy](https://www.codzee.io/privacy)
- [Terms](https://www.codzee.io/terms)

## Requirements

- A JetBrains IDE, version 2025.3 or newer
- A Codzee account, and a repository connected to Codzee (found from the `origin` remote, or `upstream`)
- Git
- A trusted project: the plugin doesn't run git in a project you haven't trusted

Remote Development, WSL projects, Code With Me and self-hosted Codzee are not supported yet.

## Development

Needs a JDK to start Gradle; the build downloads Java 21 and the IDE by itself.

```bash
./gradlew check buildPlugin     # tests, then the plugin ZIP in build/distributions
./gradlew verifyPlugin          # JetBrains' compatibility checks
```

To try the plugin without an account, run a pretend Codzee on your computer and an IDE that talks to it:

```bash
./gradlew fakeCodzee
./gradlew runIde -PcodzeeApi=http://localhost:4000
```

To install the ZIP: **Settings > Plugins > gear icon > Install Plugin from Disk**.

## License

[Apache 2.0](LICENSE)
