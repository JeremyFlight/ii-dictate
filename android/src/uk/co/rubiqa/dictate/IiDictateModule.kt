/**
 * uk.co.rubiqa.dictate: speech to text for Titanium. The user taps a button, speaks, and the words arrive as text
 * while they talk. Uses Android's SpeechRecognizer: on the phone itself on Android 12 and later where the phone
 * supports it, otherwise the phone's own speech service (Google's, on most phones). Nothing is recorded to a file and
 * no audio goes to the app's server. Same JavaScript API as the iOS half.
 *
 * isAvailable() → Boolean             whether the phone has speech recognition
 * hasPermission() → Boolean           whether the microphone is allowed (RECORD_AUDIO)
 * requestPermission(callback)         asks for the microphone if needed → {granted: true} when already allowed,
 *                                     otherwise Titanium's {success, error?} once the user answers
 * start({locale, contextualStrings, onDevice, silenceTimeout, sentencePause})
 *   locale             e.g. "en-GB" (the default)
 *   contextualStrings  words and phrases to listen out for: used by on-device recognition on Android 13 and later
 *   onDevice           keep recognition on the phone where it can be (default true)
 *   silenceTimeout     seconds of quiet after speech before listening stops (default 2.5). Android treats this as a
 *                      hint: the speech service decides in the end
 *   sentencePause      Android: seconds of pause between stretches of speech that end a sentence (default 2.5). The
 *                      speech service adds no punctuation, so a full stop and a capital go in after a pause this long
 * stop()                              stops listening: the final text follows in a result event
 * cancel()                            stops listening without a result
 * isListening                         property
 *
 * Events (addEventListener):
 *   start    listening has begun
 *   partial  {text}           the words so far
 *   result   {text}           the final text (empty when nothing was heard)
 *   error    {code, message}
 *   end      listening has finished, after result or error
 *
 * SpeechRecognizer must only be touched on the main thread, so every call is passed to it there
 */

package uk.co.rubiqa.dictate

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.appcelerator.kroll.KrollDict
import org.appcelerator.kroll.KrollFunction
import org.appcelerator.kroll.KrollModule
import org.appcelerator.kroll.annotations.Kroll
import org.appcelerator.kroll.common.Log
import org.appcelerator.titanium.TiApplication
import org.appcelerator.titanium.TiBaseActivity
import org.appcelerator.titanium.util.TiConvert

@Kroll.module(name = "IiDictate", id = "uk.co.rubiqa.dictate")
class IiDictateModule : KrollModule() {

	companion object {
		private const val LCAT = "RubiqaDictate"
		private const val PERMISSION_REQUEST_CODE = 4815

		//On-device failures worth trying again with the speech service: the client or service failing, the service
		//going away, and (Android 12+) the language not supported or not downloaded (12 and 13, by number so this
		//still builds against older SDK constants)
		private const val STOP_TIMEOUT_MS = 3000L
		private const val RESTART_DELAY_MS = 150L           //Between one stretch of listening and the next
		private const val MAX_SESSION_MS = 5 * 60 * 1000L   //Listening stops by itself after this, if never stopped

		private val RETRY_ERRORS = setOf(
			SpeechRecognizer.ERROR_CLIENT,
			SpeechRecognizer.ERROR_SERVER,
			SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
			SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
			12,
			13
		)
	}//companion

	private val uiHandler = Handler(Looper.getMainLooper())
	private var recognizer: SpeechRecognizer? = null
	private var latestText = ""
	private var finished = true
	private var usingOnDevice = false
	private var heardSpeech = false
	private var retriedWithService = false
	private var loggedSound = false

	/* Android's speech service stops listening at the first pause, whatever silence length it's asked for. A coach
	   thinks, pauses and carries on, so listening restarts by itself after each stretch, until stop() is called:
	   sessionText holds the stretches already finished, and every partial and result carries all of it */
	private var sessionText = ""
	private var stopRequested = false
	private var sessionParams: KrollDict? = null

	/* Where sentences end. Google's service gives no punctuation, and ends a stretch at any short pause, so the
	   module times the pauses itself: from the end of one stretch's speech to the start of the next. A pause of at
	   least sentencePauseMs ends the sentence (a full stop, and a capital for the next word); a shorter one is a
	   pause mid-sentence (a space) */
	private var sentencePauseMs = 2500L
	private var lastSpeechEndAt = 0L
	private var stretchStartsSentence = false
	private var stretchDecided = false

	//After stop(): the result the speech service should have sent, if it hasn't
	private val stopWatchdog = Runnable {
		if (!finished) {
			Log.w(LCAT, "No answer after stopping: finishing with what was heard")
			finishWithText(latestText)
		}//if
	}

	//Listening for this long without stop() being called: stopped, as if it had been
	private val sessionLimit = Runnable {
		if (!finished) {
			Log.i(LCAT, "Listened for the longest allowed: stopping")
			requestStop()
		}//if
	}

	// JavaScript API

	@get:Kroll.getProperty
	val isListening: Boolean
		get() = !finished

	@Kroll.method
	fun isAvailable(): Boolean {

		val context = TiApplication.getInstance().applicationContext

		if (SpeechRecognizer.isRecognitionAvailable(context)) {
			return true
		}//if

		return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

	}//fun

	@Kroll.method
	fun hasPermission(): Boolean {

		val context = TiApplication.getInstance().applicationContext
		return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

	}//fun

	@Kroll.method
	fun requestPermission(@Kroll.argument(optional = true) callback: KrollFunction?) {

		if (hasPermission()) {
			reply(callback, KrollDict().apply { put("granted", true) })
			return
		}//if

		val activity = TiApplication.getAppCurrentActivity()

		if (null == activity) {
			reply(callback, KrollDict().apply {
				put("granted", false)
				put("error", "No screen to ask for permission on")
			})
			return
		}//if

		//Titanium's activities pass the answer to the callback registered for this request code, as
		//{success, code, error?} - the same shape Ti.Android.requestPermissions() gives
		if (null != callback) {
			TiBaseActivity.registerPermissionRequestCallback(PERMISSION_REQUEST_CODE, callback, krollObject)
		}//if

		activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST_CODE)

	}//fun

	@Kroll.method
	fun start(@Kroll.argument(optional = true) params: KrollDict?) {

		val options = params ?: KrollDict()
		uiHandler.post { startListening(options) }

	}//fun

	@Kroll.method
	fun stop() {

		uiHandler.post { requestStop() }

	}//fun

	private fun requestStop() {

		if (finished) {
			return
		}//if

		stopRequested = true

		//Between two stretches of listening: nothing to wait for
		if (null == recognizer) {
			finishWithText("")
			return
		}//if

		recognizer?.stopListening()

		//Some speech services never answer stopListening (no result, no error), which left the app listening for
		//good. If nothing has come back in time, finish with the words heard so far
		uiHandler.removeCallbacks(stopWatchdog)
		uiHandler.postDelayed(stopWatchdog, STOP_TIMEOUT_MS)

	}//fun

	@Kroll.method
	fun cancel() {

		uiHandler.post {
			recognizer?.cancel()
			finish()
		}//post

	}//fun

	// Listening

	private fun startListening(params: KrollDict) {

		//Already listening: start again cleanly
		if (!finished) {
			recognizer?.cancel()
			finish()
		}//if

		if (!hasPermission()) {
			fail("permission", "The microphone isn't allowed")
			return
		}//if

		latestText = ""
		sessionText = ""
		stopRequested = false
		sessionParams = params
		lastSpeechEndAt = 0L
		stretchStartsSentence = false
		stretchDecided = false
		sentencePauseMs = if (params.containsKeyAndNotNull("sentencePause")) (TiConvert.toDouble(params, "sentencePause") * 1000).toLong() else 2500L
		finished = false
		retriedWithService = false

		uiHandler.removeCallbacks(sessionLimit)
		uiHandler.postDelayed(sessionLimit, MAX_SESSION_MS)

		begin(params, TiConvert.toBoolean(params, "onDevice", true))

	}//fun

	/* Creates a recogniser and starts it listening. On the phone itself where it can be (Android 12+), otherwise the
	   phone's speech service. Called again, once, without on-device recognition when that fails before any speech
	   is heard: some phones (Samsung's among them) say they can recognise on the device but haven't the language
	   downloaded, or their on-device service fails outright, and nothing was being written into the notes */
	private fun begin(params: KrollDict, blnWantOnDevice: Boolean) {

		val activity: Activity? = TiApplication.getAppCurrentActivity()
		val context = activity ?: TiApplication.getInstance().applicationContext

		val blnOnDevice = blnWantOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
			&& SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

		recognizer = if (blnOnDevice) {
			SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
		} else if (SpeechRecognizer.isRecognitionAvailable(context)) {
			SpeechRecognizer.createSpeechRecognizer(context)
		} else {
			null
		}//if

		usingOnDevice = blnOnDevice
		heardSpeech = false

		if (null == recognizer) {
			fail("unavailable", "Speech recognition isn't available on this phone")
			return
		}//if

		val locale = TiConvert.toString(params, "locale") ?: "en-GB"
		val decSilence = if (params.containsKeyAndNotNull("silenceTimeout")) TiConvert.toDouble(params, "silenceTimeout") else 2.5
		val intSilenceMs = (decSilence * 1000).toLong()

		loggedSound = false
		Log.i(LCAT, "Listening: " + (if (blnOnDevice) "on the device" else "speech service") + ", " + locale
			+ " (Android " + Build.VERSION.SDK_INT + ", " + Build.MANUFACTURER + " " + Build.MODEL
			+ ", service: " + (android.provider.Settings.Secure.getString(context.contentResolver, "voice_recognition_service") ?: "default") + ")")

		val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
			putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
			putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
			putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
			putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
			putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)

			if (blnOnDevice) {
				putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
			}//if

			//A hint only (Google's service mostly decides for itself). With no timeout (0: listen until stopped) a
			//longer pause is asked for anyway, so each stretch is cut short less often
			val intHintMs = if (intSilenceMs > 0) intSilenceMs else 3000L
			putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, intHintMs)
			putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, intHintMs)

			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {

				//Punctuation and capitals, where the speech service supports it
				putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)

				val arrStrings = params.getStringArray("contextualStrings")
				if (null != arrStrings && arrStrings.isNotEmpty()) {
					putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(arrStrings.toList()))
				}//if

			}//if
		}//apply

		recognizer?.setRecognitionListener(object : RecognitionListener {

			override fun onReadyForSpeech(params: Bundle?) {
				Log.i(LCAT, "Ready for speech")
				fire("start", KrollDict())
			}//fun

			override fun onBeginningOfSpeech() {
				heardSpeech = true
				decideSentenceBreak()
			}//fun

			override fun onPartialResults(partialResults: Bundle?) {
				val text = firstResult(partialResults)
				if (text.isNotEmpty()) {
					heardSpeech = true
					decideSentenceBreak()
					latestText = text
					fire("partial", KrollDict().apply { put("text", joinStretch(sessionText, text)) })
				}//if
			}//fun

			override fun onResults(results: Bundle?) {
				//No full stop here: the speech service ends a stretch at any short pause, often mid-sentence.
				//The whole session's text gets one when it finishes (finishWithText)
				val text = firstResult(results).ifEmpty { latestText }
				Log.i(LCAT, "Result: " + text.length + " characters" + (if (stopRequested) "" else ", listening on"))
				endStretch(text)
			}//fun

			override fun onError(error: Int) {

				if (finished) {
					return
				}//if

				Log.w(LCAT, "Error " + error + " (" + (if (usingOnDevice) "on the device" else "speech service")
					+ ", speech heard: " + heardSpeech + ")")

				//On the device, failing before anything was heard: once more with the phone's speech service
				if (usingOnDevice && !heardSpeech && !retriedWithService && RETRY_ERRORS.contains(error)) {
					retriedWithService = true
					recognizer?.destroy()
					recognizer = null
					Log.i(LCAT, "Trying the speech service instead")
					begin(params, false)
					return
				}//if

				//Nothing heard, or heard nothing recognisable: not a failure, just no text this stretch
				if (SpeechRecognizer.ERROR_NO_MATCH == error || SpeechRecognizer.ERROR_SPEECH_TIMEOUT == error) {
					endStretch(latestText)
					return
				}//if

				//Restarting straight after a stretch can find the service still busy: try once more, a little later
				if (SpeechRecognizer.ERROR_RECOGNIZER_BUSY == error && !stopRequested && sessionText.isNotEmpty()) {
					endStretch("")
					return
				}//if

				fail(errorCode(error), errorMessage(error))

			}//fun

			//Once, so the log shows whether the microphone is hearing anything at all
			override fun onRmsChanged(rmsdB: Float) {
				if (!loggedSound && rmsdB > 0) {
					loggedSound = true
					Log.i(LCAT, "Sound heard (" + rmsdB + " dB)")
				}//if
			}//fun

			override fun onBufferReceived(buffer: ByteArray?) {}

			override fun onEndOfSpeech() {
				lastSpeechEndAt = SystemClock.elapsedRealtime()
			}//fun
			override fun onEvent(eventType: Int, params: Bundle?) {}

		})

		try {
			recognizer?.startListening(intent)
		} catch (e: Exception) {
			Log.e(LCAT, "startListening failed", e)
			fail("recognition", e.message ?: "Speech recognition couldn't start")
		}//try

	}//fun

	/* One stretch of listening has ended with this text (perhaps none). Stopped: the whole session's text is the
	   result. Otherwise listening starts again, after a moment, for the next thing the coach says */
	private fun endStretch(text: String) {

		if (stopRequested) {
			finishWithText(text)
			return
		}//if

		sessionText = joinStretch(sessionText, text)
		latestText = ""
		stretchStartsSentence = false
		stretchDecided = false

		//The stretch's final wording (punctuation included) shows straight away, not only once the next one starts
		if (sessionText.isNotEmpty()) {
			fire("partial", KrollDict().apply { put("text", sessionText) })
		}//if

		recognizer?.destroy()
		recognizer = null

		uiHandler.postDelayed({
			val params = sessionParams
			if (!finished && !stopRequested && null != params) {
				begin(params, usingOnDevice)
			} else if (!finished) {
				finishWithText("")
			}//if
		}, RESTART_DELAY_MS)

	}//fun

	private fun finishWithText(text: String) {

		fire("result", KrollDict().apply { put("text", endSentence(joinStretch(sessionText, text))) })
		finish()

	}//fun

	//Once a stretch's speech begins: whether the pause before it was long enough to end the sentence before
	private fun decideSentenceBreak() {

		if (stretchDecided) {
			return
		}//if
		stretchDecided = true

		val intPauseMs = if (lastSpeechEndAt > 0) SystemClock.elapsedRealtime() - lastSpeechEndAt else 0L
		stretchStartsSentence = (sessionText.isNotEmpty() && intPauseMs >= sentencePauseMs)

		if (sessionText.isNotEmpty()) {
			Log.i(LCAT, "Pause of " + intPauseMs + "ms: " + (if (stretchStartsSentence) "new sentence" else "same sentence"))
		}//if

	}//fun

	//This stretch's text after the session's so far: a new sentence after a long pause, otherwise carrying on
	private fun joinStretch(before: String, text: String): String {

		val strBefore = before.trim()
		val strText = text.trim()

		if (strText.isEmpty()) {
			return strBefore
		}//if

		if (strBefore.isEmpty() || !stretchStartsSentence) {
			return join(strBefore, strText)
		}//if

		return endSentence(strBefore) + " " + strText.substring(0, 1).uppercase() + strText.substring(1)

	}//fun

	//Two pieces of spoken text, one after the other
	private fun join(first: String, second: String): String {

		val a = first.trim()
		val b = second.trim()
		return if (a.isEmpty()) b else if (b.isEmpty()) a else "$a $b"

	}//fun

	private fun finish() {

		if (finished) {
			return
		}//if

		finished = true
		uiHandler.removeCallbacks(stopWatchdog)
		uiHandler.removeCallbacks(sessionLimit)
		recognizer?.destroy()
		recognizer = null
		fire("end", KrollDict())

	}//fun

	private fun fail(code: String, message: String) {

		fire("error", KrollDict().apply {
			put("code", code)
			put("message", message)
		})
		finished = false
		finish()

	}//fun

	// Helpers

	//A full stop at the end, unless the text already ends with punctuation (as the iOS half does)
	private fun endSentence(text: String): String {

		val trimmed = text.trim()

		if (trimmed.isNotEmpty() && !".?!,;:".contains(trimmed.last())) {
			return "$trimmed."
		}//if

		return trimmed

	}//fun

	private fun firstResult(bundle: Bundle?): String {

		return bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: ""

	}//fun

	private fun errorCode(error: Int): String {

		return when (error) {
			SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "permission"
			SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
			SpeechRecognizer.ERROR_AUDIO -> "audio"
			else -> "recognition"
		}//when

	}//fun

	private fun errorMessage(error: Int): String {

		return when (error) {
			SpeechRecognizer.ERROR_AUDIO -> "The microphone couldn't be used"
			SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "The microphone isn't allowed"
			SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs an internet connection on this phone"
			SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognition is busy: try again in a moment"
			SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "The speech service had a problem: try again"
			12, 13 -> "Speech recognition for English isn't set up on this phone. Check your phone's speech or voice input settings"
			else -> "Speech recognition stopped unexpectedly (error $error)"
		}//when

	}//fun

	private fun fire(name: String, data: KrollDict) {
		fireEvent(name, data)
	}//fun

	private fun reply(callback: KrollFunction?, result: KrollDict) {
		callback?.callAsync(getKrollObject(), result)
	}//fun

	override fun onDestroy(activity: Activity?) {

		uiHandler.post {
			recognizer?.cancel()
			recognizer?.destroy()
			recognizer = null
			finished = true
		}//post

		super.onDestroy(activity)

	}//fun

}//class
