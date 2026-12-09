# Developing MeetingCatcher

Notes for working on the app itself. For what it does and how to install it, see the
[README](README.md).

## Build

```bash
git clone https://github.com/jkaberg/MeetingCatcher.git
cd MeetingCatcher
./gradlew assembleDebug        # gradlew.bat on Windows
```

Kotlin, Jetpack Compose, WorkManager and plain SQLite, no other dependencies. Needs JDK 21. If your
default JDK is newer, point Gradle at 21 in your user level `~/.gradle/gradle.properties`:

```properties
org.gradle.java.home=/path/to/jdk-21
```

CI builds on `ubuntu-latest` with Temurin 21.

The debug build installs as `app.meetingcatcher.debug` next to the release build, so testing never
touches the real install's data.

## Layout

Two modules:

| Module | Holds |
|---|---|
| `parser` | Pure Kotlin/JVM, no Android. Date/time grammar, message classification, the engine, the policy and sender suggestions |
| `app` | The Android app, package `app.meetingcatcher` |

`parser`:

| File | Holds |
|---|---|
| `Normalizer`, `Library`, `DateTimeGrammar` | Norwegian date and time atoms, paired into appointments |
| `Cues` | Ignore / cancel / update / reminder / create, in that order of precedence |
| `Extractors`, `FieldAnchors` | Who and where, plus the anchors learned from the Adjust screen |
| `Engine` | Sender rule + grammar -> event, "almost" or ignore |
| `Policy` | What to do with an event given what's already in the calendar: insert, move, delete, duplicate, skip |
| `Suggester` | Finds appointment senders in the history and proposes a rule for each |

`app`:

| File | Holds |
|---|---|
| `Work` | SMS receiver, the background worker, boot receiver |
| `Processor` | Ties parser, policy, calendar and store together |
| `Store` | SQLite: messages, ledger of added events, pending questions, activity |
| `Calendars`, `SmsSource`, `Notifier`, `Health` | Platform access and the background health checks |
| `*Screen` | Compose screens |

Every added event gets an `[mc:<identity>]` marker in its description. The identity is a hash of
sender, start time and first name, which is how reminders and cancellations find the event again.

## Tests

```bash
./gradlew :parser:test
```

Golden fixtures in `parser/src/test/resources/golden/`:

- `templated.txt`: appointment SMS from business senders, anonymised
- `negatives.txt`: messages from the same senders that must not become events
- `chat.txt`: synthetic messages from people, for quick add

Android's regex engine (ICU) isn't the one on the desktop JVM, so `RegexFlags.kt` only uses
`UNICODE_CHARACTER_CLASS` where it's accepted. Test names avoid commas so the parser tests can be
dexed and run on a phone with `dalvikvm`.

End to end tests run on a real device in `app/src/androidTest/`. They use the debug app, show over the
lock screen and only write to a local "MC Test Calendar" which they create and remove again:

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm clear app.meetingcatcher.debug
for p in READ_SMS RECEIVE_SMS READ_CALENDAR WRITE_CALENDAR POST_NOTIFICATIONS; do
  adb shell pm grant app.meetingcatcher.debug android.permission.$p
done
adb shell am instrument -w -e class app.meetingcatcher.EndToEndTest \
  app.meetingcatcher.debug.test/androidx.test.runner.AndroidJUnitRunner
adb uninstall app.meetingcatcher.debug.test && adb uninstall app.meetingcatcher.debug
```

The setup test reads the phone's real SMS for the scan, but only logs counts.

## Releasing

Pushing a tag builds, runs the parser tests, signs and publishes a release. Both `1.2.3` and `v1.2.3`
work, the tag becomes `versionName` and `versionCode` is derived from it (`1.2.3` -> `10203`).

```bash
git tag 1.2.3 && git push origin 1.2.3
```

The signing key is created once and reused for the life of the app:

```bash
keytool -genkeypair -v -keystore release.jks -alias meetingcatcher \
        -keyalg RSA -keysize 2048 -validity 10000
```

CI reads it from four secrets in the `release` environment: `ANDROID_KEYSTORE_BASE64`
(`base64 -w0 release.jks`), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and
`ANDROID_KEY_PASSWORD`. Running the workflow manually from the Actions tab does a dry run, publishing
is skipped without a tag. Local release builds without a keystore are signed with the debug key.

> [!WARNING]
> Keep the keystore backed up outside the repo. Lose it and no future release can install over an
> existing one. A debug-key build can't be updated by a release-key build either, uninstall first.
