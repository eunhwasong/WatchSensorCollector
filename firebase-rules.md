# Firebase Rules for HQS Watch Sensor Collector

These rules are for a Firebase project dedicated to WatchSensorCollector. In a
shared project, merge the watch-specific rules with the existing rules for the
other apps. Check for overlapping rules that grant broader access.

## Cloud Firestore

Enable Anonymous Authentication. Register each watch for its assigned
participant before applying the rules to an active experiment:

1. Retrieve the watch's Firebase Auth UID after its first sign-in. For a debug
   build, inspect `Firebase.auth.currentUser?.uid` in Android Studio after
   `ensureSignedIn()` returns in `FirebaseBackupUploader`.
2. As a project administrator, create the document
   `watch_participant_access/{participantId}/devices/{uid}` in Firestore. The
   document's existence authorizes the watch to read individual upload and daily
   summary documents for that participant. Only project administrators should
   manage these documents. If clearing app data or reinstalling assigns a new
   UID, register the new UID and remove the old enrollment.
3. Apply the Firestore rules. Verify that an enrolled watch can upload a test
   file and update the daily summary, and that an unregistered account cannot
   get or list either collection. The uploader reads both an upload document
   and a daily summary when it processes a file.

```js
rules_version = '2';

service cloud.firestore {
  match /databases/{database}/documents {
    function isSignedIn() {
      return request.auth != null;
    }

    function isRegisteredWatch(pid) {
      return isSignedIn() && pid.matches("P[0-9A-Z]+")
        && exists(/databases/$(database)/documents/watch_participant_access/$(pid)/devices/$(request.auth.uid));
    }

    function isWatchMetadataForParticipant(pid) {
      return request.resource.data.participantId == pid
        && request.resource.data.sourceDevice == "watch";
    }

    match /users/{pid}/watch_uploads/{fileName} {
      allow get: if isRegisteredWatch(pid);
      allow create, update: if isSignedIn() && isWatchMetadataForParticipant(pid);
      allow delete: if false;
    }

    match /users/{pid}/watch_daily/{date} {
      allow get: if isRegisteredWatch(pid);
      allow create, update: if isSignedIn() && isWatchMetadataForParticipant(pid);
      allow delete: if false;
    }

    match /{document=**} {
      allow read, write: if false;
    }
  }
}
```

Researchers with project IAM permission can read data in the Firebase Console.

## Cloud Storage for Firebase

Paste in Firebase Console -> Storage -> Rules.

```js
rules_version = '2';

service firebase.storage {
  match /b/{bucket}/o {
    function isSignedIn() {
      return request.auth != null;
    }

    function isWatchCsv() {
      return request.resource != null
        && request.resource.contentType == "text/csv"
        && request.resource.name.matches(
          "backups/P[0-9A-Z]+/WatchSensorCollector/P[0-9A-Z]+_[0-9]{8}_[0-9]{6}_[0-9]{6}_watch(_retry[0-9]+)?\\.csv"
        );
    }

    match /backups/{pid}/WatchSensorCollector/{fileName} {
      allow read: if false;
      allow write: if isSignedIn() && isWatchCsv();
      allow delete: if false;
    }

    match /{allPaths=**} {
      allow read, write: if false;
    }
  }
}
```

If uploads fail with a content type mismatch, relax `request.resource.contentType == "text/csv"` or set upload metadata in the Android app.
