# Local player profiles and Creator approval

Clients use a device-local username stored in Android app preferences. It is a
presentation name only; it is not an account credential and does not change
which local SQLite game sessions belong to this installation.

Creator access requires Firebase Authentication with a verified email and an
administrator-managed `users/{uid}` Firestore document containing
`creatorApproved: true` and `accountStatus: "ACTIVE"`. After sign-in, the
`ensureUserProfile` callable creates a missing profile as
`creatorApproved: false`, `accountStatus: "CLIENT"`; it never overwrites an
existing record or grants Creator access. Payment is checked
outside QRhry; QRhry does not process payments. Registration and email
verification never grant this status.

The Android app reads the signed-in user's status to show Creator tools. This
is only a UI convenience. Callable functions check the same record before
reserving uploads, publishing, or unpublishing, and Cloud Storage rules reject
staging uploads unless the record is approved and active. Firestore denies
client writes to account records and public catalog metadata. Grant or revoke
approval using Firebase Admin Console/privileged Admin SDK access only; never
ship service-account credentials in the Android app.

Local game progress remains in SQLite `game_sessions`, `station_visits`, and
`task_attempts`. Normal active sessions resume per game after app restarts;
completed sessions remain available in history. This progress is local to the
installation and is not synchronized to Firebase.
