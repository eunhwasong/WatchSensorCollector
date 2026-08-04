# Firebase Rules for HQS Watch Sensor Collector

Use these rules after enabling Firebase Authentication with anonymous sign-in.

## Cloud Firestore

Paste in Firebase Console -> Firestore Database -> Rules.

```js
rules_version = '2';

service cloud.firestore {
  match /databases/{database}/documents {
    function isSignedIn() {
      return request.auth != null;
    }

    function isWatchMetadataForParticipant(pid) {
      return request.resource.data.participantId == pid
        && request.resource.data.sourceDevice == "watch";
    }

    match /users/{pid}/watch_uploads/{fileName} {
      allow read: if isSignedIn() && pid.matches("P[0-9A-Z]+");
      allow create, update: if isSignedIn() && isWatchMetadataForParticipant(pid);
      allow delete: if false;
    }

    match /users/{pid}/watch_daily/{date} {
      allow read: if isSignedIn() && pid.matches("P[0-9A-Z]+");
      allow create, update: if isSignedIn() && isWatchMetadataForParticipant(pid);
      allow delete: if false;
    }

    match /{document=**} {
      allow read, write: if false;
    }
  }
}
```

Researchers can still read data in the Firebase Console because console access uses project IAM, not app client rules.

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
