# SafeCircle copy guide (M20)

How we write every sentence in the app, in English and in every translation. Taken from what works in Life360 and Findmykids (research doc section 4), minus what doesn't fit us.

## The rules
1. **Title = the benefit, in a few words.** "Know they got home", not "Place alerts".
2. **One sentence under it.** If it needs two, the second one says the limit or what happens next.
3. **One main button.** The button says what happens: "Turn on", "Send check-in", never "OK" or "Submit".
4. **Numbered steps quote Android's own words**, in quotes, as the phone shows them: 1. Tap "Permissions". 2. Tap "Location". 3. Pick "Allow all the time". (A translation keeps the label Android shows in that language. When you're not sure, keep the English label in brackets.)
5. **Say the limit.** "Works only while the phone has signal." "This doesn't replace calling 112."
6. **Say what happens for both people.** "You'll get a text if they're late. They see that you set this."
7. **Consent line on anything that watches someone.** "They can see this is on and turn it off any time."
8. **Self and other.** "Turn on location" for you; "Ask %1$s to turn on location" for them.
9. **Empty states invite one action**, kindly: "Nobody here yet. Add someone you trust."
10. **Real numbers** when there is a trade-off (minutes, metres, battery %).

## Words
| Say | Not |
|-----|-----|
| battery saving / "Unrestricted" battery use | battery optimisation |
| quiet texts (they don't show in Messages) | hidden texts |
| alarms on time ("Alarms & reminders") | exact alarms |
| check-in | ping, heartbeat |
| your people / your circle | contacts, members, users |
| %1$s (their name) or "your partner" | real names, he/she |

## Style
- Plain, warm, short. You and your. No blame ("Location is off", not "You turned off location").
- Sentence case. No exclamation marks except happy confirmations, at most one.
- Numbers as digits. Times come from the phone's own format (never type "PM" into a string).
- No gender for the other person. In Hindi, use the respectful plural for the other person (गए, हैं) and forms that work for anyone (e.g. "%1$s को सूचना मिलेगी" rather than gendered verbs where possible); "आप" (respectful you).
- Red words only for SOS and alarms.

## For translators
- Every string lives in `app/src/main/res/values/strings.xml`; Hindi in `values-hi` (Marathi later). Same keys in every file (a test checks it).
- Keep every placeholder (`%1$s`, `%2$d`) exactly; you may move it inside the sentence.
- Plurals: `<plurals>` with `one` and `other` (Hindi uses the same two).
- Keep it short: buttons fit one line on a small phone (about 20 characters).
- Strings marked `<!-- safety -->` (SOS, alarms, missed check-in, automatic texts) need a native speaker's check before release.
- Technical words people know in English (SOS, SMS, GPS, PIN, QR, Wi-Fi, app) stay in Latin letters.
- Messages between phones never carry sentences, only codes, so each phone shows text in its own language.
