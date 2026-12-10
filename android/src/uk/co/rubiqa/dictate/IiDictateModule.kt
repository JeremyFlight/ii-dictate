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
 * start({locale, contextualStrings, onDevice, silenceTimeout})
 *   locale             e.g. "en-GB" (the default)
 *   contextualStrings  words and phrases to listen out for: used by on-device recognition on Android 13 and later
 *   onDevice           keep recognition on the phone where it can be (default true)
 *   silenceTimeout     seconds of quiet after speech before listening stops (default 2.5). Android treats this as a
 *                      hint: the speech service decides in the end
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
	}//companion

	private val uiHandler = Handler(Looper.getMainLooper())
	private var recognizer: SpeechRecognizer? = null
	private var latestText = ""
	private var finished = true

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

		uiHandler.post { recognizer?.stopListening() }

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

		val activity: Activity? = TiApplication.getAppCurrentActivity()
		val context = activity ?: TiApplication.getInstance().applicationContext
		val blnOnDevice = TiConvert.toBoolean(params, "onDevice", true)

		//On the phone itself where it can be (Android 12+), otherwise the phone's speech service
		recognizer = if (blnOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
			&& SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
			SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
		} else if (SpeechRecognizer.isRecognitionAvailable(context)) {
			SpeechRecognizer.createSpeechRecognizer(context)
		} else {
			null
		}//if

		if (null == recognizer) {
			fail("unavailable", "Speech recognition isn't available on this phone")
			return
		}//if

		val locale = TiConvert.toString(params, "locale") ?: "en-GB"
		val decSilence = if (params.containsKeyAndNotNull("silenceTimeout")) TiConvert.toDouble(params, "silenceTimeout") else 2.5
		val intSilenceMs = (decSilence * 1000).toLong()

		val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
			putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
			putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
			putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
			putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
			putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)

			if (blnOnDevice) {
				putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
			}//if

			if (intSilenceMs > 0) {
				putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, intSilenceMs)
				putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, intSilenceMs)
			}//if

			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {

				//Punctuation and capitals, where the speech service supports it
				putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)

				val arrStrings = params.getStringArray("contextualStrings")
				if (null != arrStrings && arrStrings.isNotEmpty()) {
					putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(arrStrings.toList()))
				}//if

			}//if
		}//apply

		latestText = ""
		finished = false

		recognizer?.setRecognitionListener(object : RecognitionListener {

			override fun onReadyForSpeech(params: Bundle?) {
				fire("start", KrollDict())
			}//fun

			override fun onPartialResults(partialResults: Bundle?) {
				val text = firstResult(partialResults)
				if (text.isNotEmpty()) {
					latestText = text
					fire("partial", KrollDict().apply { put("text", text) })
				}//if
			}//fun

			override fun onResults(results: Bundle?) {
				val text = endSentence(firstResult(results).ifEmpty { latestText })
				fire("result", KrollDict().apply { put("text", text) })
				finish()
			}//fun

			override fun onError(error: Int) {

				if (finished) {
					return
				}//if

				//Nothing heard, or heard nothing recognisable: not a failure, just no text
				if (SpeechRecognizer.ERROR_NO_MATCH == error || SpeechRecognizer.ERROR_SPEECH_TIMEOUT == error) {
					fire("result", KrollDict().apply { put("text", latestText) })
					finish()
					return
				}//if

				fail(errorCode(error), errorMessage(error))

			}//fun

			override fun onBeginningOfSpeech() {}
			override fun onRmsChanged(rmsdB: Float) {}
			override fun onBufferReceived(buffer: ByteArray?) {}
			override fun onEndOfSpeech() {}
			override fun onEvent(eventType: Int, params: Bundle?) {}

		})

		try {
			recognizer?.startListening(intent)
		} catch (e: Exception) {
			Log.e(LCAT, "startListening failed", e)
			fail("recognition", e.message ?: "Speech recognition couldn't start")
		}//try

	}//fun

	private fun finish() {

		if (finished) {
			return
		}//if

		finished = true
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
