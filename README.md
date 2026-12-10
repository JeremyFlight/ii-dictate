# ii-dictate

A Titanium module for speech to text. The user taps a button and speaks, and the words arrive as text while they
talk, ready to put into a text field. It uses each platform's own speech recognition, on the device wherever the
phone supports it. No audio is recorded to a file or sent to your server.

- One JavaScript API on iOS and Android
- Live results while the user speaks, then a final result
- Stops by itself after a pause, or when you call `stop()`
- Words and phrases to listen out for, such as specialist terms the recogniser might otherwise mishear
- Punctuation, and a full stop at the end of each sentence
- On-device recognition where available: iOS's Speech framework, and Android 12 and later

The module id is `uk.co.rubiqa.dictate`. It's built and tested with Titanium SDK 14.0.1 (Xcode 27.2), and released
under the MIT licence.

## Installing

Download the iOS and Android zips from the latest [release](../../releases), unzip both into your Titanium project
folder (they unpack into `modules/`), and add the module to `tiapp.xml`:

```xml
<module version="1.0.0">uk.co.rubiqa.dictate</module>
```

iOS asks the user before an app can use the microphone or speech recognition, and shows your reasons. Add both to
the `<plist><dict>` in `tiapp.xml`'s `<ios>` section:

```xml
<key>NSMicrophoneUsageDescription</key>
<string>The app listens when you dictate notes</string>
<key>NSSpeechRecognitionUsageDescription</key>
<string>The app turns what you say into written notes. This happens on your phone.</string>
```

On Android the module adds the `RECORD_AUDIO` permission itself, and the `<queries>` entry Android 11 and later need
before an app can find the phone's speech service.

## Using it

```js
const dictate = require("uk.co.rubiqa.dictate");

if (! dictate.isAvailable()) {
    // No speech recognition on this phone: hide the microphone button
}

dictate.addEventListener("start", () => { /* listening: show it */ });
dictate.addEventListener("partial", (e) => { textArea.value = e.text; });   // the words so far
dictate.addEventListener("result", (e) => { textArea.value = e.text; });    // the final text ("" if nothing was heard)
dictate.addEventListener("error", (e) => { alert(e.message); });            // e.code: permission, unavailable, audio, network, recognition
dictate.addEventListener("end", () => { /* finished: back to normal. Always comes last */ });

dictate.requestPermission((e) => {
    // iOS: {granted}. Android: Titanium's own answer, {success}
    if (e.granted || e.success) {
        dictate.start({
            locale: "en-GB",                                   // the default
            contextualStrings: ["cover drive", "off stump"],   // words and phrases to listen out for
            onDevice: true,                                    // the default: stay on the phone where possible
            silenceTimeout: 2.5,                               // seconds of quiet before it stops by itself (0: never)
        });
    }
});

dictate.stop();      // stop listening: the final result follows
dictate.cancel();    // stop listening, with no result
```

`hasPermission()` says whether the permissions are already granted, and `isListening` whether it's listening now.

Each `partial` and `result` event holds the whole of the session's text so far, not just the newest words, so set
the field's value rather than adding to it. To keep text that was already in the field, hold on to it when you call
`start()` and put the dictated text after it.

## How it works

- **iOS:** the Speech framework, with `AVAudioEngine` for the microphone. With `onDevice` and a phone that supports
  it, recognition uses `requiresOnDeviceRecognition`, so no audio goes to Apple and there's no one-minute limit.
  Punctuation is on from iOS 16. After a pause iOS starts a fresh transcript, so the module keeps the finished
  sentences and adds the new ones after them. The app's audio session is put back afterwards, so video and sound
  playback carry on working.
- **Android:** `SpeechRecognizer`. With `onDevice` it uses on-device recognition on Android 12 and later where the
  phone has it, and otherwise the phone's own speech service (Google's, on most phones), which needs a connection.
  Punctuation and `contextualStrings` work on Android 13 and later; the phrases are only used by on-device
  recognition. Android's speech service listens for one stretch of speech, ending at a pause, and decides itself how
  long a pause that is: `silenceTimeout` is a hint.

## Building and releasing

```bash
cd ios && ti build -p ios --build-only
cd ../android && ti build -p android --build-only
```

Each build puts a zip in its `dist` folder.

For a new version, raise `version` in both `ios/manifest` and `android/manifest`, build both, commit, and tag the
release with the same version (`git tag v1.0.1`). Attach the two zips to the GitHub release for that tag, rather than
committing them: `dist` and `build` are in `.gitignore`.

## Licence

MIT: see [LICENSE](LICENSE). Issues and pull requests are welcome.
