# MeetingCatcher

[![Release](https://img.shields.io/github/v/release/jkaberg/MeetingCatcher?sort=semver)](https://github.com/jkaberg/MeetingCatcher/releases/latest)
[![Build](https://github.com/jkaberg/MeetingCatcher/actions/workflows/release.yml/badge.svg)](https://github.com/jkaberg/MeetingCatcher/actions/workflows/release.yml)
[![License](https://img.shields.io/github/license/jkaberg/MeetingCatcher)](LICENSE)
[![Android](https://img.shields.io/badge/Android-14%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com/about/versions/14)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Buy me a coffee](https://img.shields.io/badge/Buy%20me%20a%20coffee-FFDD00?logo=buymeacoffee&logoColor=black)](https://buymeacoffee.com/jkaberg)

Android app that turns appointment SMS into calendar events.

With kids in the house there's an steady stream of SMS from the dentist, the doctor, the taxi, the car workshop and so on, and every one of them has to be typed into the calendar by hand. Most of them follow the same template every time, so this app reads them as they arrive and puts the appointment in the calendar - Norwegian dates and times, reminders, reschedules and cancellations included.

## What it does

- Scans the SMS history on first start and suggests the senders that send appointments
- Per sender: add automatically or ask first, which calendar, and the reminder
- Understands Norwegian dates and times, eg `19.11.2026, kl. 10:30`, `onsdag 15. kl 14.30` or `i morgen kl 16`
- Reminder SMS don't create duplicates, a new time moves the event and a cancellation removes it
- Asks instead of guessing when something is off - two offered times, wrong weekday, a new booking that might replace an old one
- All-day events for messages with only a date, like waste pickup
- Checks the calendar first, so appointments you already added yourself aren't added twice
- Adjust screen for senders it gets wrong: tap the words that hold the time, name or place, or write a regex with named groups
- Quick add from the share menu or text selection, for messages from actual people
- Activity log with undo, and a list of what happened to every SMS
- Catches up on SMS it missed if Android killed it in the background

No internet permission, the SMS never leave the phone and app data is excluded from backups.

## Install

Grab the APK from the [latest release](https://github.com/jkaberg/MeetingCatcher/releases/latest) and install it on the phone. Needs Android 14 or newer.

The first start walks you through SMS, calendar and notification access, picking a calendar and scanning your messages. Set battery to Unrestricted when it asks, otherwise Android will most likely put the app to sleep and SMS get missed. On Samsung also make sure it's not under Settings -> Battery -> Background usage limits (Sleeping / Deep sleeping apps).

## Usage

1. Give it the permissions and pick the default calendar
2. Scan your messages and turn on the senders you want
3. That's it - new appointments land in the calendar, or in Inbox if the sender is set to ask first

If a sender is read wrong, open it under Senders -> Adjust. For a message from a person, share or select the text and pick Add to calendar.

RCS/chat messages aren't in the SMS store Android gives apps, use quick add for those.

## Building

JDK 21 and Gradle:

```bash
./gradlew assembleDebug
```

More details in [DEVELOPMENT.md](DEVELOPMENT.md).

## Contributing

Issues and PRs are welcome, however please include an example SMS (with personal details removed) if something is read wrong. If you want an feature, open an issue first so we can discuss it.

## License

[MIT](LICENSE)

If this saves you some typing, feel free to buy me a coffee :-)

<a href="https://buymeacoffee.com/jkaberg"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy me a coffee" height="41" width="174"></a>
