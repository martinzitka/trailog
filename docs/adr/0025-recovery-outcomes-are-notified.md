# 25. Recovery outcomes are notified, and Resume goes through the app

Date: 2026-12-23

## Status

Accepted

## Context

CLAUDE.md's recovery table says the user is told about each outcome: resume automatically and
notify, notify with Resume / Finish actions, finalise automatically and notify. The M1.5 Record
criteria add that an interrupted activity is shown on next open "showing the gap length and what
was done about it".

On-device testing on 2026-12-23 found that recovery did the right thing with the data in all three
branches, but told the user about only one. The 15 min–3 h prompt was on the Record screen. An
automatic resume and an automatic finalisation happened silently, and there was no notification
for any branch. A ride over the three-hour line was saved without a word, and the user would only
find it by scrolling History.

Recovery often runs with no screen to show anything on, at boot or when the system restarts the
killed service, so the app alone cannot cover it.

## Decision

**Every recovery outcome posts a notification on its own channel, `recovery`.** This is separate
from the ongoing recording notification, which is low importance and goes away with the service.
There is one recovery notification at a time, so a newer outcome replaces an older one. It is
withdrawn once the interrupted-session question is answered, whether in the app or from the
notification.

**The two automatic outcomes are also reported in the app.** `RecordingEngine.recoveryReport`
holds a `RecoveryReport` (activity, decision, gap) until the user dismisses it. The Record screen
shows it as a card above every state, so an automatic resume is reported during the recording it
resumed, and an automatic finalisation on the ready screen. The prompt branch has no report,
because the question itself is already on screen. Without the in-app report, a user who has denied
notifications would again be told nothing.

**On the prompt notification, Resume opens the app and Finish does not.** Resume restarts the
location foreground service. On Android 14+ a background start of that service needs
`ACCESS_BACKGROUND_LOCATION`, which the user may not have granted. An Activity in the foreground
can always start it, so Resume is a PendingIntent to `MainActivity`. Finish starts no service, so
it is a broadcast to an unexported receiver, and it waits for the save to reach disk before the
receiver returns.

**A notification's action can outlive its question.** The user may have answered in the app, or
the process may be fresh. `answerPrompt` runs startup recovery first, which does nothing if it has
already run. It acts only if a session is still awaiting an answer and it is the one the
notification named. Otherwise it withdraws the notification and does nothing else.

## Consequences

- The recovery table in CLAUDE.md is now implemented as written.
- Finish from the notification saves the ride without offering to name it. Finishing in the app
  still offers. The ride keeps its derived title, and it can be named from Activity detail.
- Recording one more thing needs no new mechanism: a new outcome is a method on `RecoveryNotifier`
  and, if it acts without asking, a `RecoveryReport`.
