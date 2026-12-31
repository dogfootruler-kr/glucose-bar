# Changelog

Each release needs a section here, headed `## vX.Y.Z`, before its tag is pushed: the release
workflow publishes that section as the release notes and stops if it's missing.

## v1.9.0 — 2027-01-01
- Food today: the calories, protein, fat and carbs you've eaten, next to the recommended amounts for you, in the Android and Mac apps, on the web page and in the Windows tray's menu. Fill in your profile once, in the app's settings or on the web page, or type your own calorie goal. It's a general estimate, not medical advice, and doesn't change insulin suggestions (see Calories and nutrition in the README)
- Meal estimates also give calories, protein and fat, which you can correct by hand. The journal shows them for each meal and adds up each day's calories
- Meals from the last 30 days get their calories, protein and fat filled in by the AI once the server is updated; nothing else about them changes

## v1.8.0 — 2026-12-30
- Android: a notification offers to log your workout after a visit to a Butfit gym, as Butfit doesn't share those with Health Connect. It's the time between opening Butfit when you arrive and when you leave; log it with one tap, or tap the notification to change it first. Turn it on in the settings, under Exercise

## v1.7.0 — 2026-12-22
- Before you exercise, the apps and web page show the lowest your glucose is expected to go, from the trend, carbs still digesting, insulin still active and what such sessions usually take off, and suggest fast carbs to consider first when that's too low. It's an estimate to check (see Exercise in the README)
- Android 14 or later: workouts that your gym's app or watch saves in Health Connect are logged by themselves, with the intensity estimated from heart rate or speed. Turn it on in the settings, under Exercise. Workouts already in the log aren't added twice
- Logging exercise asks whether you're starting now, done, or planning it, and your recent sessions can be picked with a tap. On Android, a session in progress shows on the home screen with where glucose is heading and a Stop button
- Low alerts now also come a little earlier during light exercise, and say "during" instead of "after" while you're still exercising

## v1.6.0 — 2026-12-22
Android app:
- Amounts can be typed: tap the units (or the exercise minutes) and enter the number, hold − or + to change it quickly, or tap one of your recent doses. A new long-acting entry starts at your last long-acting dose
- One large button at the bottom, above the keyboard, saves the entry and says what it will log, such as "Add meal and 5 u rapid"; problems show right above it
- Changing the carbs no longer leaves the previous dose suggestion on screen, or in the dose to log, while the new one is worked out
- An entry you're writing isn't lost: leaving asks first, and it survives Android closing the app in the background (such as while taking a photo). If the server's answer gets lost while saving, the app says the entry may have been saved, so a dose isn't logged twice
- Opens with the last readings and journal, also without a connection, and only downloads what changed; meal photos are kept on the phone. Saved and deleted entries show at once
- Pull down to refresh; connection problems show at the top with a Retry button; the page scrolls when you swipe up or down over the chart; the journal keeps its place and filter when you come back to it
- The reading's age keeps counting while the server can't be reached, an old forecast is no longer shown, and times follow the phone's time zone while travelling

Mac app and web page:
- A new long-acting entry starts at your last long-acting dose, your recent doses can be picked with a click, and on the Mac the units added with a meal can be typed too
- The save button says what it will log, such as "Add meal and 5 u rapid", and saved and deleted entries show at once
- Changing the carbs no longer leaves the previous dose suggestion on screen, or in the dose to log, while the new one is worked out
- If the server's answer gets lost while saving, they say the entry may have been saved. If a meal was saved but its insulin wasn't, they say so instead of leaving the meal to be added a second time. A failed delete is reported
- Connection problems show at the top with a Retry button, and an old forecast is no longer shown
- Web page: a half-written entry is still there after the page reloads or after editing another one (except its photo), a new entry's time stays at now while the page is open, and the reading's age keeps counting without a connection

## v1.5.2 — 2026-12-17
- Mac app, faster with the same answers as before: everything is fetched at once instead of one after the other over connections kept open, with compressed answers, and what hasn't changed isn't downloaded or read again. Answers are read off the main thread, and timestamps much faster. Photos are decoded in the background, the journal's small ones at the size they're shown, and kept rather than downloaded each time they appear. The menu bar is redrawn only when it changes

## v1.5.1 — 2026-12-17
- Includes everything in v1.5.0 below, whose release didn't build, so this is the first release with correction suggestions
- Faster server, with the same answers as before: with a year of readings, everything an app fetches after a new reading takes about 45 ms to work out instead of 375, and the meal list 4 ms instead of 250 when nothing changed. Recent readings and finished meals are kept in memory, and the database connection stays open
- Less data and battery: connections are reused, answers are compressed, and the Android app doesn't download or read again what hasn't changed
- Android: refreshing no longer runs on the main thread, what the screens need is fetched at once instead of one after the other, photos are decoded at the size they're shown, and the notification and widget are redrawn only when they change
- Web page: fetches everything at once, and only the reading while its tab is in the background
- Windows tray: the icon is redrawn only when it changes

## v1.5.0 — 2026-11-28
- Correction suggestions: when glucose has been above your target range for 30 minutes and isn't coming down, the Mac, Android and Windows apps notify you of a suggested correction dose, and the web page shows it. It's left out within 3 hours of logged rapid insulin or while carbs are still digesting. It uses the dose suggestion's own rules (insulin still active taken off, the dose cap, nothing when heading low), comes only for at least 1 u, and repeats at most every 2 hours. It's a suggestion to check before dosing, and each app has a switch for it. Settings are under `"correctionAlerts"` in `config.json` (see Correction suggestions in the README)

## v1.4.0 — 2026-11-28
- Safer dose suggestions: never more than a quarter of your usual daily dose or 15 u (marked "capped"); no insulin when you're below range or the forecast says you'll be low within 30 minutes; a rising trend no longer adds insulin on top of a meal still digesting or insulin still working; and the adjustment from past meals only moves the carb part, by at most 2 u up. All limits can be changed under `"dosing"` in `config.json` (see Dose safety limits in the README)
- The apps, web page and Windows tray show dose warnings more clearly, most serious first: heading low and below range in red, a capped dose and a missed long-acting dose in orange
- Long-acting checks (`GET /basal`): a warning on the dose suggestion when no long-acting has been logged for 26 hours, how glucose drifts while fasting, and long-acting's share of the daily dose. They only inform and don't change doses
- A low now has to last 15 minutes to count, so a single dip (such as lying on the sensor) no longer cuts learning short or marks a dose "too much"
- More accurate learning: corrections are only learned from with nothing else active, including ones after which glucose rose; the daily dose is the median of fully logged days; carb ratios stay within half and twice the rule of thumb and change gradually around 04:00, 11:00 and 16:00
- New settings in `config.json`: `"timezone"` for a server in another time zone than you (such as a cloud VM), `"insulin"` for Fiasp or Lyumjev, and `"targets"` for the web page's range and dose target
- Meals can be logged as slow (high fat or protein) on the web page, so their carbs count as absorbing over 5 hours
- Tests run on every push and pull request, and before each release

## v1.3.1 — 2026-11-26
- The server Mac no longer idle-sleeps while it's plugged in, so the server stays reachable after the display turns off (closing the lid still sleeps it, unless an external display is connected). Existing installs pick this up with this update
- Meal photos that are missing from disk (e.g. left on a previous Mac) are no longer offered to the apps and web page, and asking for one returns "not found" instead of an error

## v1.3.0 — 2026-11-24
- The server can use the Gemini API or any OpenAI-compatible API (Groq, a local Ollama model, OpenRouter, …) instead of Claude for photo carb estimates, the dose adjustment from past meals and weekly summaries, so it can run on a free cloud VM without a Claude subscription. Set it under `"ai"` in `config.json` (see AI providers in the README); Claude stays the default
- Gemini moves on from Gemini 3.8 Flash to 3.6 Flash and then 3.5 Flash-Lite while a model is overloaded or out of free quota, and busy answers are retried
- The apps and web page no longer name Claude ("Estimate carbs", "AI estimate"), and say when AI isn't set up on the server

## v1.2.3 — 2026-10-26
- The menu bar popup always fits its content: it no longer shows a transparent band above or below it after the content changed while it was closed (it's now a standard popover, like other menu bar apps)

## v1.2.2 — 2026-10-24
- The web page has the GlucoseBar icon as its favicon
- The web page's tab title shows the latest value and trend arrow (e.g. "123 → · Glucose"), or how old the reading is when it's more than 20 minutes old

## v1.2.1 — 2026-10-22
- The server isn't Mac-only: the README explains running it on Linux or Windows (password in `config.json`), and the apps' server settings no longer say it has to be a Mac
- The server stops with a clear message when the password is missing outside macOS, instead of failing to run the Keychain tool
- README screenshots of the Mac, Android and web apps

## v1.2.0 — 2026-10-22
- Android app: glucose in the status bar and a home screen widget, low/high/heading-low/no-data alerts (lows can break through Do Not Disturb), chart, stats, journal, meal/insulin/exercise logging with photo carb estimates, dose suggestions and the weekly summary. Install `GlucoseBar.apk` from the release; it updates itself

## v1.1.0 — 2026-10-21
- The suggested dose for a meal now allows for how the same food went before: Claude compares the meal with your last 90 days of meals, however you worded them ("half chicken (200g)" or "200g chicken"), and adjusts the formula's number for doses that ran high or low, with a one-line reason (kept between half and 1.5× the formula's number)

## v1.0.3 — 2026-10-21
- Check for Updates shows what's new in the latest release, with an Install button, instead of installing right away

## v1.0.2 — 2026-10-21
- Releases are built with Xcode 27, so the app looks the same as a local build (full-width chart range picker, current Settings layout)

## v1.0.1 — 2026-10-21
- Updates are also checked at login and whenever GlucoseBar opens, not only every 6 hours
- Settings → Server shows the version, with a Check for Updates button
- Windows tray menu: Check for updates

## v1.0.0 — 2026-10-21
First release.
- Installs from GitHub releases with one command on Mac and Windows, and updates itself every 6 hours
- The server only answers requests addressed to known host names and only accepts JSON changes, so other websites open in your browser can't read your data or add entries
- Includes everything so far: menu bar glucose with trend and forecast, alerts, meal, insulin and exercise log with Claude carb estimates, journal, meal scores, dose suggestions, exercise model, weekly summary, web page and Windows tray
