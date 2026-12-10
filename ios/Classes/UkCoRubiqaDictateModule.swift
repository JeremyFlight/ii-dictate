//
//  UkCoRubiqaDictateModule.swift
//  uk.co.rubiqa.dictate
//
//  Speech to text for Titanium: the user taps a button, speaks, and the words arrive as text while they talk. Uses
//  Apple's Speech framework, on the device where the phone supports it, so no audio leaves the phone and nothing is
//  recorded to a file. The Android half has the same JavaScript API.
//
//  isAvailable() → Bool                     whether speech recognition can be used for the locale (default en-GB)
//  hasPermission() → Bool                   whether both speech recognition and the microphone are allowed
//  requestPermission(callback)              asks for both if needed → {granted, error?}
//  start({locale, contextualStrings, onDevice, silenceTimeout})
//    locale             e.g. "en-GB" (the default)
//    contextualStrings  words and phrases to listen out for, e.g. ["front foot", "off stump"]
//    onDevice           keep recognition on the phone where it can be (default true)
//    silenceTimeout     seconds of quiet after speech before listening stops by itself (default 2.5, 0 for never)
//  stop()                                   stops listening: the final text follows in a result event
//  cancel()                                 stops listening without a result
//  isListening                              property
//
//  Events (addEventListener):
//    start    listening has begun
//    partial  {text}           the words so far, replaced as recognition improves
//    result   {text}           the final text (empty when nothing was heard)
//    error    {code, message}
//    end      listening has finished, after result or error
//

import AVFoundation
import Speech
import TitaniumKit
import UIKit

@objc(UkCoRubiqaDictateModule)
class UkCoRubiqaDictateModule: TiModule {

    private let audioEngine = AVAudioEngine()
    private var recognizer: SFSpeechRecognizer?
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private var silenceTimer: Timer?
    private var silenceTimeout: TimeInterval = 2.5
    private var latestText = ""

    //Sentences already finished in this listening session. After a pause iOS reports the end of the utterance and
    //starts a fresh transcript, which no longer includes the earlier words, so they're kept here
    private var committedText = ""
    private var lastUtterance = ""
    private var cancelled = false
    private var finished = true

    //The app's audio session as it was before listening, put back afterwards so video playback still has sound
    private var previousCategory: AVAudioSession.Category?
    private var previousMode: AVAudioSession.Mode?

    func moduleGUID() -> String {
        return "99814812-d3fa-4b97-9093-697cd79ffb19"
    }//func

    override func moduleId() -> String! {
        return "uk.co.rubiqa.dictate"
    }//func

    // MARK: - JavaScript API

    @objc public var isListening: Bool {
        return !finished
    }//var

    @objc(isAvailable:)
    func isAvailable(arguments: [Any]?) -> Bool {

        let locale = (arguments?.first as? String) ?? "en-GB"
        return SFSpeechRecognizer(locale: Locale(identifier: locale))?.isAvailable ?? false

    }//func

    @objc(hasPermission:)
    func hasPermission(arguments: [Any]?) -> Bool {

        return SFSpeechRecognizer.authorizationStatus() == .authorized && microphoneGranted()

    }//func

    @objc(requestPermission:)
    func requestPermission(arguments: [Any]?) {

        let callback = arguments?.first as? KrollCallback

        SFSpeechRecognizer.requestAuthorization { status in

            guard status == .authorized else {
                self.reply(callback, ["granted": false, "error": "Speech recognition isn't allowed"])
                return
            }//guard

            self.requestMicrophone { granted in
                self.reply(callback, granted ? ["granted": true] : ["granted": false, "error": "The microphone isn't allowed"])
            }//requestMicrophone

        }//requestAuthorization

    }//func

    @objc(start:)
    func start(arguments: [Any]?) {

        let params = (arguments?.first as? [String: Any]) ?? [:]

        DispatchQueue.main.async {
            self.startListening(params)
        }//async

    }//func

    @objc(stop:)
    func stop(arguments: [Any]?) {

        DispatchQueue.main.async {
            self.finishAudio()
        }//async

    }//func

    @objc(cancel:)
    func cancel(arguments: [Any]?) {

        DispatchQueue.main.async {
            self.cancelled = true
            self.task?.cancel()
            self.finish()
        }//async

    }//func

    // MARK: - Listening

    private func startListening(_ params: [String: Any]) {

        //Already listening: start again cleanly
        if !finished {
            cancelled = true
            task?.cancel()
            finish()
        }//if

        guard hasPermission(arguments: nil) else {
            fail("permission", "Speech recognition or the microphone isn't allowed")
            return
        }//guard

        let locale = (params["locale"] as? String) ?? "en-GB"

        guard let recognizer = SFSpeechRecognizer(locale: Locale(identifier: locale)), recognizer.isAvailable else {
            fail("unavailable", "Speech recognition isn't available right now")
            return
        }//guard

        self.recognizer = recognizer
        silenceTimeout = TiUtils.doubleValue(params["silenceTimeout"], def: 2.5)
        latestText = ""
        committedText = ""
        lastUtterance = ""
        cancelled = false
        finished = false

        let request = SFSpeechAudioBufferRecognitionRequest()
        request.shouldReportPartialResults = true
        request.taskHint = .dictation
        request.contextualStrings = (params["contextualStrings"] as? [String]) ?? []

        //On the phone where it can be: no audio is sent to Apple, and there's no one-minute limit
        if TiUtils.boolValue(params["onDevice"], def: true) && recognizer.supportsOnDeviceRecognition {
            request.requiresOnDeviceRecognition = true
        }//if

        if #available(iOS 16.0, *) {
            request.addsPunctuation = true
        }//if

        self.request = request

        do {

            let session = AVAudioSession.sharedInstance()
            previousCategory = session.category
            previousMode = session.mode
            try session.setCategory(.record, mode: .measurement, options: .duckOthers)
            try session.setActive(true, options: .notifyOthersOnDeactivation)

            let input = audioEngine.inputNode
            input.removeTap(onBus: 0)
            input.installTap(onBus: 0, bufferSize: 1024, format: input.outputFormat(forBus: 0)) { [weak self] buffer, _ in
                self?.request?.append(buffer)
            }//installTap

            audioEngine.prepare()
            try audioEngine.start()

        } catch {
            fail("audio", "The microphone couldn't be started: " + error.localizedDescription)
            return
        }//do

        task = recognizer.recognitionTask(with: request) { [weak self] result, error in
            DispatchQueue.main.async {
                self?.handle(result, error)
            }//async
        }//recognitionTask

        fire("start", [:])
        restartSilenceTimer()

    }//func

    private func handle(_ result: SFSpeechRecognitionResult?, _ error: Error?) {

        if finished || cancelled {
            return
        }//if

        if let result = result {

            var current = result.bestTranscription.formattedString

            //Older iOS versions don't start afresh after a pause: drop the already-finished words if they're repeated
            if !lastUtterance.isEmpty && current.lowercased().hasPrefix(lastUtterance.lowercased()) {
                current = String(current.dropFirst(lastUtterance.count)).trimmingCharacters(in: .whitespaces)
            }//if

            //Metadata comes with the last result of an utterance, i.e. at a pause (iOS 14.5+)
            var blnUtteranceEnd = false

            if #available(iOS 14.5, *) {
                blnUtteranceEnd = (nil != result.speechRecognitionMetadata)
            }//if

            if result.isFinal {
                latestText = sentences(committedText, endSentence(current))
                fire("result", ["text": latestText])
                finish()
                return
            }//if

            if blnUtteranceEnd && !current.isEmpty {
                lastUtterance = result.bestTranscription.formattedString
                committedText = sentences(committedText, endSentence(current))
                latestText = committedText
            } else {
                latestText = sentences(committedText, current)
            }//if

            fire("partial", ["text": latestText])
            restartSilenceTimer()

        }//if

        if let error = error as NSError? {

            //"No speech detected" and similar endings after stop(): not a failure, just whatever was heard
            if !latestText.isEmpty || error.code == 1110 || error.code == 216 || error.code == 301 {
                fire("result", ["text": latestText])
                finish()
            } else {
                fail("recognition", error.localizedDescription)
            }//if

        }//if

    }//func

    //Quiet for silenceTimeout seconds after some speech: stop listening, and the final text follows
    private func restartSilenceTimer() {

        silenceTimer?.invalidate()
        silenceTimer = nil

        if silenceTimeout <= 0 {
            return
        }//if

        silenceTimer = Timer.scheduledTimer(withTimeInterval: silenceTimeout, repeats: false) { [weak self] _ in
            guard let self = self, !self.latestText.isEmpty else {
                return
            }//guard
            self.finishAudio()
        }//scheduledTimer

    }//func

    //No more audio: recognition finishes what it has and reports the final result
    private func finishAudio() {

        if finished {
            return
        }//if

        silenceTimer?.invalidate()
        silenceTimer = nil
        stopAudio()
        request?.endAudio()

        //Nothing said at all: there's no final result to wait for
        if latestText.isEmpty {
            task?.cancel()
            fire("result", ["text": ""])
            finish()
        }//if

    }//func

    private func stopAudio() {

        if audioEngine.isRunning {
            audioEngine.stop()
        }//if

        audioEngine.inputNode.removeTap(onBus: 0)

    }//func

    private func finish() {

        if finished {
            return
        }//if

        finished = true
        silenceTimer?.invalidate()
        silenceTimer = nil
        stopAudio()
        request = nil
        task = nil
        restoreAudioSession()
        fire("end", [:])

    }//func

    private func restoreAudioSession() {

        let session = AVAudioSession.sharedInstance()
        try? session.setActive(false, options: .notifyOthersOnDeactivation)

        if let category = previousCategory {
            try? session.setCategory(category, mode: previousMode ?? .default)
        }//if

    }//func

    private func fail(_ code: String, _ message: String) {

        fire("error", ["code": code, "message": message])
        finished = false
        finish()

    }//func

    // MARK: - Helpers

    //A full stop at the end of a sentence that doesn't already end with punctuation
    private func endSentence(_ text: String) -> String {

        let trimmed = text.trimmingCharacters(in: .whitespaces)

        if let last = trimmed.last, !".?!,;:".contains(last) {
            return trimmed + "."
        }//if

        return trimmed

    }//func

    private func sentences(_ first: String, _ second: String) -> String {

        if first.isEmpty {
            return second
        }//if

        if second.isEmpty {
            return first
        }//if

        return first + " " + second

    }//func

    private func microphoneGranted() -> Bool {

        if #available(iOS 17.0, *) {
            return AVAudioApplication.shared.recordPermission == .granted
        }//if

        return AVAudioSession.sharedInstance().recordPermission == .granted

    }//func

    private func requestMicrophone(_ completion: @escaping (Bool) -> Void) {

        if #available(iOS 17.0, *) {
            AVAudioApplication.requestRecordPermission(completionHandler: completion)
        } else {
            AVAudioSession.sharedInstance().requestRecordPermission(completion)
        }//if

    }//func

    private func fire(_ name: String, _ data: [String: Any]) {
        fireEvent(name, with: data)
    }//func

    private func reply(_ callback: KrollCallback?, _ result: [String: Any]) {
        callback?.call([result], thisObject: self)
    }//func

}//class
