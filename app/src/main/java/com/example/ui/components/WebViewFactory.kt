package com.example.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.ui.state.WebTabSession
import com.example.ui.viewmodel.WebViewCommand
import kotlinx.coroutines.flow.SharedFlow
import org.json.JSONObject
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

private val randomFirstNames = listOf("Rahim", "Karim", "Tanvir", "Sakib", "Mehedi", "Imran", "Hasan", "Rakibul", "Nayeem", "Arman", "Fahim", "Shahed", "Jubayer", "Fardin", "Abir", "Sohan", "Rifat")
private val randomLastNames = listOf("Ahmed", "Hossain", "Islam", "Khan", "Chowdhury", "Talukder", "Sarker", "Mia", "Rahman", "Uddin", "Ali", "Siddique", "Mondal", "Hossain")

private data class IsolatedWebContext(
    val profileName: String?,
    val cookieManager: CookieManager,
    val webStorage: WebStorage?
)

private val webViewIsolationMap = WeakHashMap<WebView, IsolatedWebContext>()

fun profileNameForSlot(browserSlot: Int): String = "rc_browser_${browserSlot.coerceIn(1, 5)}"

fun isMultiProfileSupported(): Boolean {
    return runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)
}

fun clearBrowserProfileData(browserSlot: Int) {
    val profileName = profileNameForSlot(browserSlot)
    if (isMultiProfileSupported()) {
        runCatching {
            val store = ProfileStore.getInstance()
            val profile = store.getProfile(profileName) ?: return
            profile.cookieManager.removeAllCookies(null)
            profile.cookieManager.flush()
            profile.webStorage.deleteAllData()
        }
    }
}

fun clearAllBrowserProfilesData() {
    if (isMultiProfileSupported()) {
        for (slot in 1..5) {
            clearBrowserProfileData(slot)
        }
    } else {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
            WebStorage.getInstance().deleteAllData()
        }
    }
}

private fun setupIsolatedProfile(webView: WebView, browserSlot: Int): IsolatedWebContext {
    val profileName = profileNameForSlot(browserSlot)
    if (isMultiProfileSupported()) {
        runCatching {
            WebViewCompat.setProfile(webView, profileName)
            val profile = WebViewCompat.getProfile(webView)
            return IsolatedWebContext(
                profileName = profileName,
                cookieManager = profile.cookieManager,
                webStorage = profile.webStorage
            )
        }
    }
    return IsolatedWebContext(
        profileName = null,
        cookieManager = CookieManager.getInstance(),
        webStorage = WebStorage.getInstance()
    )
}

private fun clearCookiesAndRun(
    cookieManager: CookieManager,
    webStorage: WebStorage?,
    webView: WebView,
    action: () -> Unit
) {
    runCatching { webStorage?.deleteAllData() }
    val invoked = AtomicBoolean(false)
    val runOnce = {
        if (invoked.compareAndSet(false, true)) {
            runCatching { cookieManager.flush() }
            action()
        }
    }
    runCatching {
        cookieManager.removeAllCookies {
            webView.post { runOnce() }
        }
    }.onFailure {
        runOnce()
    }
    webView.postDelayed({ runOnce() }, 180L)
}

fun extractFacebookCookies(cookieManager: CookieManager = CookieManager.getInstance()): Pair<String, String?> {
    val urls = listOf(
        "https://limited.facebook.com",
        "https://m.facebook.com",
        "https://www.facebook.com",
        "https://facebook.com"
    )
    val cookieMap = linkedMapOf<String, String>()
    for (u in urls) {
        val raw = cookieManager.getCookie(u).orEmpty()
        raw.split(";").forEach { part ->
            val trimmed = part.trim()
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx > 0) {
                val key = trimmed.substring(0, eqIdx).trim()
                val value = trimmed.substring(eqIdx + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty() && !value.equals("deleted", ignoreCase = true)) {
                    cookieMap[key] = value
                }
            }
        }
    }
    val fullCookie = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
    val cUser = cookieMap["c_user"]?.takeIf { it.isNotBlank() && it != "0" }
    return fullCookie to cUser
}

private class RchubWebBridge(
    private val webView: WebView,
    private val tabId: Int,
    private val cookieManager: CookieManager,
    private val isIdentifyStage: () -> Boolean,
    private val onAccountCreated: (tabId: Int, cUser: String, fullCookie: String) -> Unit,
    private val onAccountFailed: (tabId: Int, reason: String) -> Unit,
    private val onInvalidNumber: (tabId: Int, reason: String) -> Unit,
    private val onStepStatus: (tabId: Int, status: String) -> Unit,
    private val onIdentifySearchSubmitted: (tabId: Int) -> Unit,
    private val onIdentifyFreshNumber: (tabId: Int) -> Unit,
    private val onIdentifyAccountFound: (tabId: Int) -> Unit,
    private val onBeforeSignUpClick: (tabId: Int) -> Unit
) {
    @JavascriptInterface
    fun checkCookies() {
        webView.post {
            if (isIdentifyStage()) return@post
            val (fullCookie, cUser) = extractFacebookCookies(cookieManager)
            if (!cUser.isNullOrBlank()) {
                cookieManager.flush()
                onAccountCreated(tabId, cUser, fullCookie)
            }
        }
    }

    @JavascriptInterface
    fun onFailureDetected(reason: String) {
        webView.post {
            val (fullCookie, cUser) = extractFacebookCookies(cookieManager)
            if (!isIdentifyStage() && !cUser.isNullOrBlank()) {
                cookieManager.flush()
                onAccountCreated(tabId, cUser, fullCookie)
            } else {
                onAccountFailed(tabId, reason)
            }
        }
    }

    @JavascriptInterface
    fun onInvalidNumberDetected(reason: String) {
        webView.post {
            val (fullCookie, cUser) = extractFacebookCookies(cookieManager)
            if (!isIdentifyStage() && !cUser.isNullOrBlank()) {
                cookieManager.flush()
                onAccountCreated(tabId, cUser, fullCookie)
            } else {
                onInvalidNumber(tabId, reason)
            }
        }
    }

    @JavascriptInterface
    fun reportStep(status: String) {
        webView.post {
            onStepStatus(tabId, status)
        }
    }

    @JavascriptInterface
    fun onIdentifySearchSubmitted() {
        webView.post {
            if (isIdentifyStage()) {
                onIdentifySearchSubmitted(tabId)
            }
        }
    }

    @JavascriptInterface
    fun onIdentifyFreshNumber() {
        webView.post {
            if (isIdentifyStage()) {
                onIdentifyFreshNumber(tabId)
            }
        }
    }

    @JavascriptInterface
    fun onIdentifyAccountFound() {
        webView.post {
            if (isIdentifyStage()) {
                onIdentifyAccountFound(tabId)
            }
        }
    }

    @JavascriptInterface
    fun onBeforeSignUpClick() {
        webView.post {
            onBeforeSignUpClick(tabId)
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
fun createConfiguredWebView(
    context: Context,
    tabId: Int,
    initialUrl: String,
    browserSlot: Int = 1,
    clearProfileOnCreate: Boolean = true,
    getAllocatedPhone: () -> String? = { null },
    getPassword: () -> String? = { null },
    isIdentifyStage: () -> Boolean = { false },
    isIdentifySearchSubmitted: () -> Boolean = { false },
    onAccountCreated: (tabId: Int, cUser: String, fullCookie: String) -> Unit = { _, _, _ -> },
    onAccountFailed: (tabId: Int, reason: String) -> Unit = { _, _ -> },
    onInvalidNumber: (tabId: Int, reason: String) -> Unit = { _, _ -> },
    onStepStatus: (tabId: Int, status: String) -> Unit = { _, _ -> },
    onIdentifySearchSubmitted: (tabId: Int) -> Unit = {},
    onIdentifyFreshNumber: (tabId: Int) -> Unit = {},
    onIdentifyAccountFound: (tabId: Int) -> Unit = {},
    onBeforeSignUpClick: (tabId: Int) -> Unit = {},
    onUpdateState: (
        tabId: Int,
        url: String?,
        title: String?,
        progress: Int?,
        isLoading: Boolean?,
        canGoBack: Boolean?,
        canGoForward: Boolean?
    ) -> Unit
): WebView {
    return WebView(context).apply {
        val isolatedCtx = setupIsolatedProfile(this, browserSlot)
        webViewIsolationMap[this] = isolatedCtx
        val tabCookieManager = isolatedCtx.cookieManager

        setBackgroundColor(android.graphics.Color.WHITE)
        setLayerType(android.view.View.LAYER_TYPE_NONE, null)
        isVerticalScrollBarEnabled = true
        isHorizontalScrollBarEnabled = false
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Only hold touch intercept when WebView can actually scroll so parent LazyColumn remains smooth
        setOnTouchListener { view, event ->
            val canScroll = view.canScrollVertically(-1) || view.canScrollVertically(1)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (canScroll) {
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            loadsImagesAutomatically = true
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        tabCookieManager.setAcceptCookie(true)
        tabCookieManager.setAcceptThirdPartyCookies(this, true)
        addJavascriptInterface(
            RchubWebBridge(
                webView = this,
                tabId = tabId,
                cookieManager = tabCookieManager,
                isIdentifyStage = isIdentifyStage,
                onAccountCreated = onAccountCreated,
                onAccountFailed = onAccountFailed,
                onInvalidNumber = onInvalidNumber,
                onStepStatus = onStepStatus,
                onIdentifySearchSubmitted = onIdentifySearchSubmitted,
                onIdentifyFreshNumber = onIdentifyFreshNumber,
                onIdentifyAccountFound = onIdentifyAccountFound,
                onBeforeSignUpClick = onBeforeSignUpClick
            ),
            "RchubBridge"
        )

        fun injectRunner(view: WebView?, url: String?) {
            if (view == null || url == null) return
            if (!(url.contains("facebook.com") || url.contains("reg"))) return

            val fName = randomFirstNames.random(Random(System.currentTimeMillis() + tabId))
            val lName = randomLastNames.random(Random(System.currentTimeMillis() + tabId * 3))
            val escapedF = JSONObject.quote(fName)
            val escapedL = JSONObject.quote(lName)

            val randomYear = Random(System.currentTimeMillis() + tabId * 7).nextInt(1993, 2004) // 18+ age guaranteed
            val randomMonth = Random(System.currentTimeMillis() + tabId * 11).nextInt(1, 13)
            val randomDay = Random(System.currentTimeMillis() + tabId * 13).nextInt(1, 29)
            val randomAge = 2026 - randomYear

            val currentPhone = getAllocatedPhone()
            val currentPass = getPassword()
            val isIdentifyFlag = isIdentifyStage()
            val isIdentifySubmittedFlag = isIdentifySearchSubmitted()
            val escapedPhone = if (!currentPhone.isNullOrBlank()) JSONObject.quote(currentPhone) else "null"
            val escapedPass = if (!currentPass.isNullOrBlank()) JSONObject.quote(currentPass) else "null"

            val js = """
                        (function() {
                            var passedPhone = $escapedPhone;
                            var passedPass = $escapedPass;
                            var isIdentifyMode = $isIdentifyFlag;
                            var isIdentifySubmitted = $isIdentifySubmittedFlag;
                            if (passedPhone) window._rchubAllocatedPhone = passedPhone;
                            if (passedPass) window._rchubPassword = passedPass;
                            window._rchubIsIdentifyMode = isIdentifyMode;
                            window._rchubIdentifySearchSubmitted = window._rchubIdentifySearchSubmitted || isIdentifySubmitted;

                            if (typeof window._rchubInspectNow === 'function') {
                                window._rchubInspectNow();
                            }
                            if (window._rchubAutoRunning) return;
                            window._rchubAutoRunning = true;

                            var fName = $escapedF;
                            var lName = $escapedL;
                            var bDay = '$randomDay';
                            var bMonth = '$randomMonth';
                            var bYear = '$randomYear';
                            var bAge = '$randomAge';

                            var lastActionTime = 0;

                            function getReadableText(doc) {
                                if (!doc) return '';
                                var out = '';
                                try {
                                    if (doc.body) {
                                        var tc = doc.body.textContent || '';
                                        if (doc === document && tc === window._rchubCachedTextContent && window._rchubCachedReadableText !== undefined) {
                                            return window._rchubCachedReadableText;
                                        }
                                        var it = doc.body.innerText || '';
                                        out = it.trim().length >= 4 ? it : tc;
                                        if (doc === document) {
                                            window._rchubCachedTextContent = tc;
                                        }
                                    } else if (doc.documentElement) {
                                        out = doc.documentElement.textContent || '';
                                    }
                                    var frames = doc.querySelectorAll('iframe');
                                    for (var fi = 0; fi < frames.length; fi++) {
                                        try {
                                            var fd = frames[fi].contentDocument || (frames[fi].contentWindow && frames[fi].contentWindow.document);
                                            if (fd && fd.body) {
                                                var ft = (fd.body.innerText || fd.body.textContent || '').trim();
                                                if (ft) out += '\n' + ft;
                                            }
                                        } catch (fe) {}
                                    }
                                    if (doc === document) {
                                        window._rchubCachedReadableText = out || '';
                                    }
                                } catch (e) {}
                                return out || '';
                            }

                            function hasVisibleFormInput() {
                                var list = document.querySelectorAll('input, select');
                                for (var i = 0; i < list.length; i++) {
                                    if (isVisible(list[i])) return true;
                                }
                                return false;
                            }

                            function isVisible(el) {
                                return !!(el && (el.offsetParent !== null || el.getClientRects().length > 0));
                            }

                            function findVisibleInput(selector) {
                                var list = document.querySelectorAll(selector);
                                for (var i = 0; i < list.length; i++) {
                                    if (isVisible(list[i])) return list[i];
                                }
                                return null;
                            }

                            function setInputVal(el, val) {
                                if (!el) return;
                                var proto = el.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                                var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                                if (setter) {
                                    setter.call(el, val);
                                } else {
                                    el.value = val;
                                }
                                el.dispatchEvent(new Event('input', { bubbles: true }));
                                el.dispatchEvent(new Event('change', { bubbles: true }));
                            }

                            function triggerClick(el) {
                                if (!el) return;
                                var target = el.closest('button, [role="button"], a, input[type="submit"], input[type="button"]') || el;
                                var opts = { bubbles: true, cancelable: true, view: window };
                                try { target.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch(e){}
                                try { target.dispatchEvent(new MouseEvent('mousedown', opts)); } catch(e){}
                                try { target.dispatchEvent(new PointerEvent('pointerup', opts)); } catch(e){}
                                try { target.dispatchEvent(new MouseEvent('mouseup', opts)); } catch(e){}
                                target.click();
                            }

                            function digitsOnly(s) {
                                return String(s || '').replace(/\D/g, '');
                            }

                            function findNextButton() {
                                // Direct submit / websubmit buttons
                                var submitBtns = document.querySelectorAll('button[name="websubmit"], button[type="submit"], input[type="submit"]');
                                for (var s = 0; s < submitBtns.length; s++) {
                                    if (isVisible(submitBtns[s])) return submitBtns[s];
                                }

                                // Common action button candidates
                                var candidates = document.querySelectorAll('button, div[role="button"], a[role="button"], input[type="button"], span');
                                for (var i = 0; i < candidates.length; i++) {
                                    var el = candidates[i];
                                    if (!isVisible(el)) continue;
                                    var txt = (el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                                    if (!txt) continue;
                                    if (
                                        txt === 'cancel' || txt === 'back' || txt === 'বাতিল' ||
                                        txt.indexOf('create') !== -1 || txt.indexOf('log in') !== -1 ||
                                        txt.indexOf('লগইন') !== -1 || txt.indexOf('email') !== -1 ||
                                        txt.indexOf('ইমেইল') !== -1 || txt.indexOf('already have') !== -1
                                    ) continue;
                                    if (
                                        txt === 'next' || txt === 'continue' || txt === 'submit' ||
                                        txt === 'sign up' || txt === 'signup' || txt === 'register' ||
                                        txt === 'পরবর্তী' || txt === 'সামনে' || txt === 'চালিয়ে যান' || txt === 'এগিয়ে যান' ||
                                        txt === 'সাইন আপ' || txt === 'সাইন-আপ' || txt === 'নিবন্ধন' ||
                                        txt.indexOf('next') === 0 || txt.indexOf('continue') === 0 ||
                                        txt.indexOf('sign up') !== -1 || txt.indexOf('সাইন আপ') !== -1 ||
                                        txt.indexOf('নিবন্ধন') !== -1
                                    ) {
                                        return el.closest('button, [role="button"], a, input') || el;
                                    }
                                }

                                // Facebook mobile touchable submit buttons
                                var touchables = document.querySelectorAll('[data-sigil*="submit"]');
                                for (var t = 0; t < touchables.length; t++) {
                                    if (isVisible(touchables[t])) return touchables[t];
                                }

                                return null;
                            }

                            function isSignUpActionButton(el, isFinalStep) {
                                if (isFinalStep) return true;
                                if (!el) return false;
                                var nameAttr = (el.getAttribute && el.getAttribute('name') || '').toLowerCase();
                                if (nameAttr === 'websubmit') return true;
                                var txt = (el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                                return (
                                    txt === 'sign up' || txt === 'signup' || txt === 'register' ||
                                    txt === 'সাইন আপ' || txt === 'সাইন-আপ' || txt === 'নিবন্ধন' ||
                                    txt.indexOf('sign up') !== -1 || txt.indexOf('signup') !== -1 ||
                                    txt.indexOf('সাইন আপ') !== -1 || txt.indexOf('নিবন্ধন') !== -1
                                );
                            }

                            function findSignUpButton() {
                                var submitBtns = document.querySelectorAll('button[name="websubmit"], button[type="submit"], input[type="submit"]');
                                for (var s = 0; s < submitBtns.length; s++) {
                                    if (isVisible(submitBtns[s])) return submitBtns[s];
                                }

                                var candidates = document.querySelectorAll('button, div[role="button"], a[role="button"], input[type="button"], span');
                                for (var i = 0; i < candidates.length; i++) {
                                    var el = candidates[i];
                                    if (!isVisible(el)) continue;
                                    var txt = (el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                                    if (!txt) continue;
                                    if (
                                        txt === 'cancel' || txt === 'back' || txt === 'বাতিল' ||
                                        txt.indexOf('create') !== -1 || txt.indexOf('log in') !== -1 ||
                                        txt.indexOf('লগইন') !== -1 || txt.indexOf('email') !== -1 ||
                                        txt.indexOf('ইমেইল') !== -1 || txt.indexOf('already have') !== -1
                                    ) continue;
                                    if (
                                        txt === 'sign up' || txt === 'signup' || txt === 'register' ||
                                        txt === 'সাইন আপ' || txt === 'সাইন-আপ' || txt === 'নিবন্ধন' ||
                                        txt.indexOf('sign up') !== -1 || txt.indexOf('signup') !== -1 ||
                                        txt.indexOf('সাইন আপ') !== -1 || txt.indexOf('নিবন্ধন') !== -1
                                    ) {
                                        return el.closest('button, [role="button"], a, input') || el;
                                    }
                                }
                                return null;
                            }

                            function setSelectValue(selectElem, targetVal) {
                                if (!selectElem) return false;
                                var valStr = String(targetVal).trim();
                                var valInt = parseInt(valStr, 10);
                                var matched = false;

                                for (var i = 0; i < selectElem.options.length; i++) {
                                    var opt = selectElem.options[i];
                                    var optVal = (opt.value || '').trim();
                                    var optTxt = (opt.text || '').trim();
                                    if (optVal === valStr || optTxt === valStr || (valInt && parseInt(optVal, 10) === valInt)) {
                                        selectElem.selectedIndex = i;
                                        matched = true;
                                        break;
                                    }
                                }

                                if (!matched && selectElem.options.length > 1) {
                                    if (valInt && valInt > 1900 && selectElem.options.length > 20) {
                                        selectElem.selectedIndex = Math.min(selectElem.options.length - 1, 24);
                                    } else if (valInt >= 1 && valInt <= 12 && selectElem.options.length <= 13) {
                                        selectElem.selectedIndex = Math.min(selectElem.options.length - 1, valInt);
                                    } else {
                                        selectElem.selectedIndex = 1;
                                    }
                                    matched = true;
                                }

                                selectElem.dispatchEvent(new Event('input', { bubbles: true }));
                                selectElem.dispatchEvent(new Event('change', { bubbles: true }));
                                return matched;
                            }

                            function findIdentifySearchButton() {
                                var direct = document.querySelectorAll('button[name="did_submit"], button[id="did_submit"], input[name="did_submit"], button[type="submit"], input[type="submit"]');
                                for (var d = 0; d < direct.length; d++) {
                                    if (!isVisible(direct[d])) continue;
                                    var dt = (direct[d].innerText || direct[d].textContent || direct[d].value || '').trim().toLowerCase();
                                    if (dt.indexOf('cancel') !== -1 || dt.indexOf('বাতিল') !== -1) continue;
                                    return direct[d];
                                }
                                var candidates = document.querySelectorAll('button, div[role="button"], a[role="button"], input[type="button"], span');
                                for (var i = 0; i < candidates.length; i++) {
                                    var el = candidates[i];
                                    if (!isVisible(el)) continue;
                                    var txt = (el.innerText || el.textContent || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                                    if (!txt) continue;
                                    if (
                                        txt.indexOf('cancel') !== -1 || txt.indexOf('বাতিল') !== -1 ||
                                        txt.indexOf('not you') !== -1 || txt.indexOf('create') !== -1
                                    ) continue;
                                    if (
                                        txt === 'search' || txt === 'খুঁজুন' || txt === 'অনুসন্ধান' || txt === 'সার্চ' ||
                                        txt === 'continue' || txt === 'চালিয়ে যান' || txt.indexOf('search') === 0
                                    ) {
                                        return el.closest('button, [role="button"], a, input') || el;
                                    }
                                }
                                return null;
                            }

                            function runAutoSteps() {
                                if (window._rchubWaitingProxyForSignUp) return;
                                var now = Date.now();
                                if (now - lastActionTime < 750) return;

                                var curUrl = (window.location && window.location.href ? window.location.href : '').toLowerCase();
                                var inIdentifyStage = !!(window._rchubIsIdentifyMode || curUrl.indexOf('/login/identify') !== -1 || curUrl.indexOf('/recover') !== -1);
                                if (inIdentifyStage) {
                                    if (window._rchubAllocatedPhone && !window._rchubWaitingNewNumber) {
                                        var idInput = findVisibleInput('input[name="email"], input[id="identify_email"], input[type="tel"], input[type="text"], input[placeholder*="mobile" i], input[placeholder*="phone" i], input[placeholder*="email" i], input[placeholder*="নম্বর" i], input[aria-label*="mobile" i], input[aria-label*="phone" i], input[aria-label*="নম্বর" i]');
                                        if (idInput) {
                                            var idTargetDigits = digitsOnly(window._rchubAllocatedPhone);
                                            var idCurDigits = digitsOnly(idInput.value);
                                            if (idTargetDigits ? (idCurDigits !== idTargetDigits) : (idInput.value !== window._rchubAllocatedPhone)) {
                                                setInputVal(idInput, window._rchubAllocatedPhone);
                                            }
                                            var idFilledDigits = digitsOnly(idInput.value);
                                            var idIsFilled = idTargetDigits ? (idFilledDigits === idTargetDigits) : (idInput.value === window._rchubAllocatedPhone);
                                            if (idIsFilled && window._rchubIdentifySubmittedFor !== window._rchubAllocatedPhone && !window._rchubIdentifySearchSubmitted) {
                                                var searchBtn = findIdentifySearchButton();
                                                if (searchBtn) {
                                                    var blankTxt = ((document.body && document.body.innerText) ? document.body.innerText : '').replace(/\s+/g, ' ').toLowerCase();
                                                    window._rchubBlankCreateCount = (blankTxt.match(/create\s+(?:a\s+|new\s+)?account|অ্যাকাউন্ট\s*তৈরি|নতুন\s*অ্যাকাউন্ট/g) || []).length;
                                                    window._rchubHadCreateOnBlank = window._rchubBlankCreateCount > 0;
                                                    window._rchubIdentifySubmittedFor = window._rchubAllocatedPhone;
                                                    window._rchubIdentifySearchSubmitted = true;
                                                    window._rchubPauseErrorUntil = Date.now() + 1400;
                                                    lastActionTime = now;
                                                    if (window.RchubBridge) {
                                                        window.RchubBridge.onIdentifySearchSubmitted();
                                                    }
                                                    setTimeout(function() { triggerClick(searchBtn); }, 250);
                                                }
                                            }
                                        }
                                    }
                                    return;
                                }

                                // Registration page auto-fill (/reg/)
                                var hasPhoneOnScreen = false;
                                var phoneReadyToAdvance = false;
                                var phoneInput = findVisibleInput('input[type="tel"], input[name="reg_email__"], input[name="reg_email"], input[name*="contact"], input[name*="phone"], input[id="contact_point"], input[placeholder*="mobile" i], input[placeholder*="phone" i], input[placeholder*="নম্বর" i], input[aria-label*="mobile" i], input[aria-label*="phone" i], input[aria-label*="নম্বর" i]');
                                if (phoneInput) {
                                    hasPhoneOnScreen = true;
                                    if (window._rchubAllocatedPhone && !window._rchubWaitingNewNumber) {
                                        var targetDigits = digitsOnly(window._rchubAllocatedPhone);
                                        var currentDigits = digitsOnly(phoneInput.value);
                                        if (targetDigits ? (currentDigits !== targetDigits) : (phoneInput.value !== window._rchubAllocatedPhone)) {
                                            setInputVal(phoneInput, window._rchubAllocatedPhone);
                                        }
                                        var filledDigits = digitsOnly(phoneInput.value);
                                        var isFilled = targetDigits ? (filledDigits === targetDigits) : (phoneInput.value === window._rchubAllocatedPhone);
                                        if (isFilled && window._rchubPhoneSubmittedFor !== window._rchubAllocatedPhone) {
                                            phoneReadyToAdvance = true;
                                        }
                                    }
                                }

                                // 1. Name Step
                                var fnameInput = findVisibleInput('input[name="firstname"], input[id="firstname"], input[name*="first"]');
                                var lnameInput = findVisibleInput('input[name="lastname"], input[id="lastname"], input[name*="last"]');
                                var nameReadyToAdvance = false;
                                if (fnameInput && lnameInput) {
                                    if (!fnameInput.value) setInputVal(fnameInput, fName);
                                    if (!lnameInput.value) setInputVal(lnameInput, lName);
                                    if (fnameInput.value && lnameInput.value && !hasPhoneOnScreen) {
                                        nameReadyToAdvance = true;
                                    }
                                }

                                function pickNewAdultDob() {
                                    var yr = 1991 + Math.floor(Math.random() * 11);
                                    var mo = 1 + Math.floor(Math.random() * 12);
                                    var dy = 1 + Math.floor(Math.random() * 28);
                                    bYear = String(yr);
                                    bMonth = String(mo);
                                    bDay = String(dy);
                                    bAge = String(2026 - yr);
                                }

                                function findBirthdaySelects() {
                                    var daySel = document.querySelector('select[name="birthday_day"], select[id="day"], select[name="day"], select[aria-label*="day" i], select[aria-label*="দিন"]');
                                    var monthSel = document.querySelector('select[name="birthday_month"], select[id="month"], select[name="month"], select[aria-label*="month" i], select[aria-label*="মাস"]');
                                    var yearSel = document.querySelector('select[name="birthday_year"], select[id="year"], select[name="year"], select[aria-label*="year" i], select[aria-label*="বছর"]');
                                    if (!(daySel && monthSel && yearSel)) {
                                        var allSels = [];
                                        var rawSels = document.querySelectorAll('select');
                                        for (var si = 0; si < rawSels.length; si++) {
                                            if (isVisible(rawSels[si])) allSels.push(rawSels[si]);
                                        }
                                        if (allSels.length >= 3) {
                                            for (var sj = 0; sj < allSels.length; sj++) {
                                                var candSel = allSels[sj];
                                                if (!yearSel && candSel.options.length > 35) yearSel = candSel;
                                                else if (!monthSel && candSel.options.length >= 12 && candSel.options.length <= 14) monthSel = candSel;
                                                else if (!daySel && candSel.options.length >= 28 && candSel.options.length <= 35) daySel = candSel;
                                            }
                                        }
                                    }
                                    if (daySel && monthSel && yearSel && (isVisible(yearSel) || isVisible(daySel) || isVisible(monthSel))) {
                                        return { day: daySel, month: monthSel, year: yearSel };
                                    }
                                    return null;
                                }

                                function findBirthdayInputs() {
                                    var dateEl = findVisibleInput('input[type="date"], input[name="birthday"], input[name*="birth" i], input[id*="birthday" i], input[aria-label*="birthday" i], input[aria-label*="date of birth" i], input[placeholder*="birthday" i], input[placeholder*="জন্ম"]');
                                    var dayEl = findVisibleInput('input[name="birthday_day"], input[name="day"], input[id="day"], input[aria-label*="day" i], input[placeholder*="day" i], input[aria-label*="দিন"], input[placeholder*="দিন"]');
                                    var monthEl = findVisibleInput('input[name="birthday_month"], input[name="month"], input[id="month"], input[aria-label*="month" i], input[placeholder*="month" i], input[aria-label*="মাস"], input[placeholder*="মাস"]');
                                    var yearEl = findVisibleInput('input[name="birthday_year"], input[name="year"], input[id="year"], input[aria-label*="year" i], input[placeholder*="year" i], input[aria-label*="বছর"], input[placeholder*="বছর"]');
                                    var ageEl = findVisibleInput('input[name="age"], input[name*="age" i], input[type="tel"][placeholder*="age" i], input[type="number"][placeholder*="age" i], input[placeholder*="বয়স"], input[placeholder*="বয়স"]');
                                    return {
                                        dateEl: dateEl,
                                        dayEl: dayEl,
                                        monthEl: monthEl,
                                        yearEl: yearEl,
                                        ageEl: ageEl
                                    };
                                }

                                function hasBirthdayControlsVisible() {
                                    if (findBirthdaySelects()) return true;
                                    var inp = findBirthdayInputs();
                                    return !!(inp.dateEl || (inp.dayEl && inp.monthEl && inp.yearEl) || inp.ageEl);
                                }

                                function applyBirthdayValues(forceUpdate) {
                                    var applied = false;
                                    var dobKey = bYear + '-' + bMonth + '-' + bDay;
                                    var sels = findBirthdaySelects();
                                    if (sels) {
                                        var currentYearNum = parseInt(sels.year.value || '0', 10);
                                        if (forceUpdate || !currentYearNum || currentYearNum > 2006 || window._rchubDobAppliedKey !== dobKey) {
                                            setSelectValue(sels.day, bDay);
                                            setSelectValue(sels.month, bMonth);
                                            setSelectValue(sels.year, bYear);
                                            window._rchubDobAppliedKey = dobKey;
                                        }
                                        applied = true;
                                    }

                                    var inp = findBirthdayInputs();
                                    var mPadded = bMonth.length === 1 ? '0' + bMonth : bMonth;
                                    var dPadded = bDay.length === 1 ? '0' + bDay : bDay;
                                    if (inp.dateEl) {
                                        if (forceUpdate || !inp.dateEl.value || window._rchubDobAppliedKey !== dobKey) {
                                            var ph = (inp.dateEl.getAttribute('placeholder') || '').toLowerCase();
                                            var fmtVal = (inp.dateEl.type !== 'date' && ph.indexOf('dd/mm') !== -1)
                                                ? (dPadded + '/' + mPadded + '/' + bYear)
                                                : (inp.dateEl.type !== 'date' && ph.indexOf('mm/dd') !== -1)
                                                    ? (mPadded + '/' + dPadded + '/' + bYear)
                                                    : (bYear + '-' + mPadded + '-' + dPadded);
                                            setInputVal(inp.dateEl, fmtVal);
                                            window._rchubDobAppliedKey = dobKey;
                                        }
                                        applied = true;
                                    }

                                    if (inp.dayEl && inp.monthEl && inp.yearEl) {
                                        if (forceUpdate || !inp.dayEl.value || !inp.monthEl.value || !inp.yearEl.value || window._rchubDobAppliedKey !== dobKey) {
                                            setInputVal(inp.dayEl, dPadded);
                                            setInputVal(inp.monthEl, mPadded);
                                            setInputVal(inp.yearEl, bYear);
                                            window._rchubDobAppliedKey = dobKey;
                                        }
                                        applied = true;
                                    }

                                    if (inp.ageEl) {
                                        if (forceUpdate || !inp.ageEl.value || parseInt(inp.ageEl.value, 10) < 18 || window._rchubDobAppliedKey !== dobKey) {
                                            setInputVal(inp.ageEl, bAge);
                                            window._rchubDobAppliedKey = dobKey;
                                        }
                                        applied = true;
                                    }

                                    return applied;
                                }

                                // 2 & 3. Birthday / Date of Birth / Age Step (18+)
                                var bdayReadyToAdvance = false;
                                var hasBirthdayOnScreen = applyBirthdayValues(false);
                                if (hasBirthdayOnScreen) {
                                    if (!hasPhoneOnScreen && !window._rchubBirthdaySubmitted) {
                                        bdayReadyToAdvance = true;
                                    }
                                } else {
                                    window._rchubBirthdaySubmitted = false;
                                }

                                // 4. Gender Step (randomly pick Female/Male and advance)
                                var genderReadyToAdvance = false;
                                var genderSelected = false;
                                var genderRadios = document.querySelectorAll('input[type="radio"][name="sex"], input[type="radio"][name*="sex" i], input[type="radio"][name*="gender" i]');
                                var visibleRadios = [];
                                for (var g = 0; g < genderRadios.length; g++) {
                                    var r = genderRadios[g];
                                    var rHost = r.closest('label, div, li') || r;
                                    if (isVisible(r) || isVisible(rHost)) {
                                        visibleRadios.push(r);
                                    }
                                }
                                if (visibleRadios.length > 0) {
                                    var anyChecked = false;
                                    for (var g2 = 0; g2 < visibleRadios.length; g2++) {
                                        if (visibleRadios[g2].checked) { anyChecked = true; break; }
                                    }
                                    if (!anyChecked) {
                                        var stdRadios = [];
                                        for (var g3 = 0; g3 < visibleRadios.length; g3++) {
                                            var cand = visibleRadios[g3];
                                            var candVal = String(cand.value || '').trim();
                                            var candLbl = ((cand.closest('label') || cand.parentElement || cand).innerText || '').toLowerCase();
                                            if (candVal !== '-1' && candLbl.indexOf('custom') === -1 && candLbl.indexOf('কাস্টম') === -1) {
                                                stdRadios.push(cand);
                                            }
                                        }
                                        var pool = stdRadios.length > 0 ? stdRadios : visibleRadios;
                                        var pick = pool[Math.floor(Math.random() * pool.length)];
                                        var clickTarget = pick.closest('label') || pick;
                                        pick.checked = true;
                                        pick.dispatchEvent(new Event('input', { bubbles: true }));
                                        pick.dispatchEvent(new Event('change', { bubbles: true }));
                                        try { triggerClick(clickTarget); } catch(e){}
                                    }
                                    genderSelected = true;
                                } else {
                                    var genderSelect = document.querySelector('select[name="sex"], select[name*="gender" i]');
                                    if (isVisible(genderSelect) && genderSelect.options.length > 1) {
                                        var curVal = String(genderSelect.value || '').trim();
                                        if (!curVal || curVal === '0' || curVal === '-1') {
                                            var validIdx = [];
                                            for (var si = 0; si < genderSelect.options.length; si++) {
                                                var ov = String(genderSelect.options[si].value || '').trim();
                                                var ot = (genderSelect.options[si].text || '').toLowerCase();
                                                if (ov && ov !== '0' && ov !== '-1' && ot.indexOf('custom') === -1 && ot.indexOf('select') === -1) {
                                                    validIdx.push(si);
                                                }
                                            }
                                            if (validIdx.length > 0) {
                                                genderSelect.selectedIndex = validIdx[Math.floor(Math.random() * validIdx.length)];
                                                genderSelect.dispatchEvent(new Event('input', { bubbles: true }));
                                                genderSelect.dispatchEvent(new Event('change', { bubbles: true }));
                                            }
                                        }
                                        genderSelected = !!(genderSelect.value && genderSelect.value !== '0');
                                    } else {
                                        var roleRadios = document.querySelectorAll('[role="radio"]');
                                        var validRoleRadios = [];
                                        var roleChecked = false;
                                        for (var rr = 0; rr < roleRadios.length; rr++) {
                                            var rel = roleRadios[rr];
                                            if (!isVisible(rel)) continue;
                                            var rtxt = (rel.innerText || rel.textContent || rel.getAttribute('aria-label') || '').trim().toLowerCase();
                                            if (rtxt.indexOf('female') !== -1 || rtxt.indexOf('male') !== -1 || rtxt.indexOf('মহিলা') !== -1 || rtxt.indexOf('নারী') !== -1 || rtxt.indexOf('পুরুষ') !== -1) {
                                                validRoleRadios.push(rel);
                                                if (rel.getAttribute('aria-checked') === 'true') {
                                                    roleChecked = true;
                                                }
                                            }
                                        }
                                        if (validRoleRadios.length > 0) {
                                            if (!roleChecked) {
                                                var rolePick = validRoleRadios[Math.floor(Math.random() * validRoleRadios.length)];
                                                triggerClick(rolePick);
                                            }
                                            genderSelected = true;
                                        }
                                    }
                                }

                                if (genderSelected) {
                                    if (!window._rchubGenderSubmitted) {
                                        genderReadyToAdvance = true;
                                    }
                                } else {
                                    window._rchubGenderSubmitted = false;
                                }

                                // 5. Password Step (auto-fill configured password when visible & advance/Sign Up)
                                var hasPassOnScreen = false;
                                var passReadyToAdvance = false;
                                var passInput = findVisibleInput('input[type="password"], input[name="reg_passwd__"], input[autocomplete="new-password"], input[name*="passwd" i], input[name*="pass" i], input[id*="pass" i], input[placeholder*="password" i], input[placeholder*="পাসওয়ার্ড"], input[placeholder*="পাসওয়ার্ড"], input[aria-label*="password" i], input[aria-label*="পাসওয়ার্ড"], input[aria-label*="পাসওয়ার্ড"]');
                                if (passInput) {
                                    hasPassOnScreen = true;
                                    if (window._rchubPassword) {
                                        if (passInput.value !== window._rchubPassword) {
                                            setInputVal(passInput, window._rchubPassword);
                                        }
                                        if (passInput.value === window._rchubPassword && window._rchubPassSubmittedFor !== window._rchubPassword) {
                                            passReadyToAdvance = true;
                                        }
                                    }
                                }

                                // 6. OTP Confirmation Step (checked BEFORE final Sign Up so code screen never triggers Sign Up)
                                var hasOtpOnScreen = false;
                                var otpReadyToAdvance = false;
                                if (!hasPhoneOnScreen && !hasPassOnScreen) {
                                    var otpInput = findVisibleInput('input[name="code"], input[name="n"], input[autocomplete="one-time-code"], input[name*="code" i], input[id*="code" i], input[placeholder*="code" i], input[placeholder*="কোড"], input[aria-label*="code" i], input[aria-label*="কোড"]');
                                    if (otpInput) {
                                        hasOtpOnScreen = true;
                                        if (window._rchubOtp) {
                                            if (otpInput.value !== window._rchubOtp) {
                                                setInputVal(otpInput, window._rchubOtp);
                                            }
                                            if (otpInput.value === window._rchubOtp && window._rchubOtpSubmittedFor !== window._rchubOtp) {
                                                otpReadyToAdvance = true;
                                            }
                                        }
                                    }
                                }

                                // 7. Final Sign Up confirmation screen after Password step (works even if page reloaded)
                                var finalSignUpReady = false;
                                if (!hasPhoneOnScreen && !hasPassOnScreen && !hasOtpOnScreen && !fnameInput && !hasBirthdayOnScreen && !genderSelected && !window._rchubSignUpClicked) {
                                    if (findSignUpButton()) {
                                        finalSignUpReady = true;
                                    }
                                }

                                // Advance automatically on Name, 18+ Age/Birthday, Phone, Gender, Password, Final Sign Up, or OTP step
                                var stepReady = nameReadyToAdvance || bdayReadyToAdvance || phoneReadyToAdvance || genderReadyToAdvance || passReadyToAdvance || finalSignUpReady || otpReadyToAdvance;
                                if (stepReady && (!hasPhoneOnScreen || phoneReadyToAdvance) && (!hasPassOnScreen || passReadyToAdvance) && (!hasOtpOnScreen || otpReadyToAdvance)) {
                                    var btn = finalSignUpReady ? findSignUpButton() : findNextButton();
                                    if (btn) {
                                        var stepMsg = '';
                                        var triggersSignUpProxy = finalSignUpReady || (passReadyToAdvance && isSignUpActionButton(btn, false));
                                        if (nameReadyToAdvance) {
                                            stepMsg = 'Filling profile...';
                                        }
                                        if (bdayReadyToAdvance) {
                                            window._rchubBirthdaySubmitted = true;
                                            window._rchubPauseErrorUntil = Date.now() + 1400;
                                            stepMsg = 'Setting birthday...';
                                        }
                                        if (phoneReadyToAdvance) {
                                            window._rchubPhoneSubmittedFor = window._rchubAllocatedPhone;
                                            window._rchubPauseErrorUntil = Date.now() + 1400;
                                            stepMsg = 'Submitting number...';
                                        }
                                        if (genderReadyToAdvance) {
                                            window._rchubGenderSubmitted = true;
                                            stepMsg = 'Selecting gender & clicking Next...';
                                        }
                                        if (passReadyToAdvance) {
                                            window._rchubPassSubmittedFor = window._rchubPassword;
                                            window._rchubPauseErrorUntil = Date.now() + 1600;
                                            stepMsg = triggersSignUpProxy ? 'Connecting proxy & clicking Sign Up...' : 'Filling password & clicking Next...';
                                        }
                                        if (finalSignUpReady) {
                                            window._rchubSignUpClicked = true;
                                            window._rchubPauseErrorUntil = Date.now() + 1800;
                                            stepMsg = 'Clicking Sign Up...';
                                        }
                                        if (otpReadyToAdvance) {
                                            window._rchubOtpSubmittedFor = window._rchubOtp;
                                            window._rchubPauseErrorUntil = Date.now() + 1400;
                                            stepMsg = 'Submitting OTP code...';
                                        }
                                        if (stepMsg && window.RchubBridge && window._rchubLastReportedStep !== stepMsg) {
                                            window._rchubLastReportedStep = stepMsg;
                                            window.RchubBridge.reportStep(stepMsg);
                                        }
                                        lastActionTime = now;
                                        if (triggersSignUpProxy) {
                                            window._rchubSignUpClicked = true;
                                            window._rchubWaitingProxyForSignUp = true;
                                            window._rchubPendingSignUpBtn = btn;
                                            window._rchubConfirmSignUpClick = function() {
                                                if (!window._rchubWaitingProxyForSignUp) return;
                                                window._rchubWaitingProxyForSignUp = false;
                                                var targetBtn = window._rchubPendingSignUpBtn || findSignUpButton() || findNextButton();
                                                window._rchubPendingSignUpBtn = null;
                                                window._rchubPauseErrorUntil = Date.now() + 2000;
                                                if (targetBtn) {
                                                    triggerClick(targetBtn);
                                                }
                                            };
                                            if (window.RchubBridge && typeof window.RchubBridge.onBeforeSignUpClick === 'function') {
                                                window.RchubBridge.onBeforeSignUpClick();
                                                setTimeout(function() {
                                                    if (window._rchubWaitingProxyForSignUp && window._rchubConfirmSignUpClick) {
                                                        window._rchubConfirmSignUpClick();
                                                    }
                                                }, 9000);
                                            } else {
                                                window._rchubConfirmSignUpClick();
                                            }
                                            return;
                                        }
                                        setTimeout(function() { triggerClick(btn); }, 350);
                                        return;
                                    }
                                }
                            }

                            var tickCount = 0;
                            var invalidNumberPatterns = [
                                'invalid phone',
                                'invalid mobile',
                                'invalid number',
                                'number is invalid',
                                'phone number is invalid',
                                'mobile number is invalid',
                                'looks invalid',
                                'not a valid phone',
                                'not a valid mobile',
                                'not a valid number',
                                'enter a valid phone',
                                'enter a valid mobile',
                                'enter a valid number',
                                'please enter a valid',
                                'valid mobile number',
                                'valid phone number',
                                'already associated',
                                'already in use',
                                'another account is using',
                                'সঠিক নম্বর',
                                'সঠিক মোবাইল',
                                'বৈধ নয়',
                                'অবৈধ নম্বর',
                                'অবৈধ মোবাইল'
                            ];

                            var failPatterns = [
                                'sorry, something went wrong',
                                'sorry something went wrong',
                                'something went wrong',
                                'sorry, this feature',
                                "we're sorry",
                                'there was a problem',
                                'we ran into a problem',
                                'having trouble',
                                'please try again',
                                'try again later',
                                'try again',
                                'rate limit',
                                'account limit',
                                'reached the limit',
                                'reached a limit',
                                'we limit',
                                'limit how often',
                                'daily limit',
                                'creation limit',
                                'sign up limit',
                                'signup limit',
                                'limit reached',
                                'limit exceeded',
                                'slow down',
                                'too many attempts',
                                'too many requests',
                                "you've tried too many",
                                'temporarily blocked',
                                'temporarily restricted',
                                'action blocked',
                                'blocked from',
                                'temporarily unavailable',
                                "you can't use this feature",
                                "feature isn't available",
                                "this page isn't available",
                                "page isn't available",
                                "content isn't available",
                                "couldn't create",
                                'could not create',
                                "can't create",
                                'cannot create',
                                'unable to create',
                                'unable to process',
                                "couldn't process",
                                'could not process',
                                "couldn't register",
                                'your account has been disabled',
                                'account has been disabled',
                                'we disabled your account',
                                'account disabled',
                                'your account has been suspended',
                                'account has been suspended',
                                'we suspended your account',
                                'suspended your account',
                                '180 days',
                                'confirm your identity',
                                'we need more information',
                                'upload a photo',
                                'upload your id',
                                'take a selfie',
                                'video selfie',
                                'request a review',
                                'suspicious activity',
                                'automated behavior',
                                'security check',
                                "confirm you're human",
                                'enter the characters',
                                'captcha',
                                'there was an error',
                                'an error occurred',
                                'an error has occurred',
                                'unknown error',
                                'unexpected error',
                                'internal server error',
                                'error creating',
                                'registration error',
                                'registration failed',
                                'session expired',
                                'incorrect code',
                                'invalid code',
                                'wrong code',
                                'code expired',
                                'weak password',
                                'password must be',
                                'choose a more secure password',
                                'choose a different name',
                                'name is not allowed',
                                'follow our name policy',
                                'age requirement',
                                'not eligible',
                                'কিছু ভুল হয়েছে',
                                'কিছু একটা সমস্যা হয়েছে',
                                'অ্যাকাউন্ট তৈরি করা যায়নি',
                                'আবার চেষ্টা করুন',
                                'পরে চেষ্টা করুন',
                                'সমস্যা হয়েছে',
                                'দুঃখিত',
                                'অ্যাকাউন্ট বন্ধ',
                                'স্থগিত',
                                'সীমা অতিক্রম',
                                'লিমিট',
                                'সীমা',
                                'অনেকবার চেষ্টা',
                                'সাময়িকভাবে ব্লক',
                                'নিরাপত্তা যাচাই',
                                'পরিচয় নিশ্চিত করুন',
                                'সেশন মেয়াদোত্তীর্ণ',
                                'কোডটি সঠিক নয়',
                                'ভুল কোড',
                                'ত্রুটি'
                            ];

                            function failNow(reason) {
                                var cleanReason = (reason || 'Something went wrong').replace(/\s+/g, ' ').trim();
                                if (!cleanReason) cleanReason = 'Something went wrong';
                                window._rchubResultLocked = true;
                                window._rchubWaitingNewNumber = false;
                                if (window.RchubBridge) {
                                    window.RchubBridge.onFailureDetected(cleanReason.slice(0, 140));
                                }
                            }

                            function notifyInvalidNumber(reason) {
                                failNow(reason || 'Invalid phone number');
                            }

                            function isRedCssColor(cssVal) {
                                if (!cssVal) return false;
                                var m = /rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([0-9.]+))?\s*\)/i.exec(cssVal);
                                if (!m) return false;
                                var r = parseInt(m[1], 10);
                                var g = parseInt(m[2], 10);
                                var b = parseInt(m[3], 10);
                                var a = m[4] !== undefined ? parseFloat(m[4]) : 1.0;
                                if (isNaN(a) || a < 0.25) return false;
                                return r >= 145 && g <= 115 && b <= 115 && (r - Math.max(g, b)) >= 55;
                            }

                            function extractContainerMessage(el) {
                                var cur = el;
                                for (var step = 0; step < 4 && cur; step++) {
                                    var t = (cur.innerText || cur.textContent || '').replace(/\s+/g, ' ').trim();
                                    if (t.length >= 4 && t.length <= 200) {
                                        return t;
                                    }
                                    cur = cur.parentElement;
                                }
                                var aria = (el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title') || el.getAttribute('alt'))) || '';
                                if (aria && aria.trim().length >= 3) {
                                    return aria.trim();
                                }
                                return '';
                            }

                            function findRedErrorIndicatorReason() {
                                try {
                                    // 1) Inputs explicitly marked invalid
                                    var invalidEls = document.querySelectorAll('[aria-invalid="true"]');
                                    for (var iv = 0; iv < invalidEls.length; iv++) {
                                        var invEl = invalidEls[iv];
                                        if (!isVisible(invEl)) continue;
                                        var errId = invEl.getAttribute('aria-errormessage') || invEl.getAttribute('aria-describedby') || '';
                                        if (errId) {
                                            var ids = errId.split(/\s+/);
                                            for (var k = 0; k < ids.length; k++) {
                                                var targetErr = document.getElementById(ids[k]);
                                                if (targetErr && isVisible(targetErr)) {
                                                    var tTxt = (targetErr.innerText || targetErr.textContent || '').replace(/\s+/g, ' ').trim();
                                                    if (tTxt.length >= 4 && tTxt.length <= 220) return tTxt;
                                                }
                                            }
                                        }
                                        var invParentMsg = extractContainerMessage(invEl.parentElement || invEl);
                                        if (invParentMsg) return invParentMsg;
                                        return 'Invalid input error';
                                    }

                                    // 2) Targeted error/red selectors only (fast, avoids full-page layout thrashing)
                                    var candidates = document.querySelectorAll('[role="alert"], [data-sigil*="error"], #reg_error, #reg_error_inner, ._585n, .uiBoxRed, [class*="error" i], [aria-live="assertive"], [style*="color" i], svg, input[name]');
                                    var limitCount = Math.min(candidates.length, 45);
                                    for (var i = 0; i < limitCount; i++) {
                                        var el = candidates[i];
                                        if (!isVisible(el)) continue;
                                        var tag = (el.tagName || '').toUpperCase();
                                        if (tag === 'BUTTON' || tag === 'A' || tag === 'SELECT') continue;
                                        if (el.closest && el.closest('button, [role="button"], a[role="button"]')) continue;

                                        var cs = window.getComputedStyle(el);
                                        if (!cs) continue;
                                        var hasRedColor = isRedCssColor(cs.color);
                                        var hasRedBg = isRedCssColor(cs.backgroundColor);
                                        var hasRedBorder = isRedCssColor(cs.borderTopColor) || isRedCssColor(cs.borderBottomColor) || isRedCssColor(cs.borderLeftColor) || isRedCssColor(cs.borderRightColor);
                                        var hasRedSvg = tag === 'SVG' && (isRedCssColor(cs.fill) || isRedCssColor(cs.stroke));

                                        if (hasRedColor || hasRedBg || hasRedBorder || hasRedSvg) {
                                            var directTxt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                                            if (tag !== 'INPUT' && directTxt.length >= 4 && directTxt.length <= 240) {
                                                return directTxt;
                                            }
                                            var containerMsg = extractContainerMessage(el);
                                            if (containerMsg && containerMsg.length >= 4) {
                                                return containerMsg;
                                            }
                                            return 'Red error indicator detected';
                                        }
                                    }
                                } catch (e) {}
                                return null;
                            }

                            function extractMatchedLine(rawBody, pattern) {
                                try {
                                    var lines = (rawBody || '').split(/\n+/);
                                    for (var i = 0; i < lines.length; i++) {
                                        var ln = lines[i].replace(/\s+/g, ' ').trim();
                                        var lnNorm = ln.replace(/[\u2018\u2019\u02BC]/g, "'").toLowerCase();
                                        if (lnNorm.indexOf(pattern) !== -1 && ln.length >= 4) {
                                            return ln.slice(0, 140);
                                        }
                                    }
                                } catch (e) {}
                                return pattern;
                            }

                            function isBirthdayAlertBanner(lowerTxt, birthdayVisible) {
                                if (!lowerTxt) return false;
                                if (
                                    lowerTxt.indexOf('try again') !== -1 ||
                                    lowerTxt.indexOf('something went wrong') !== -1 ||
                                    lowerTxt.indexOf('error') !== -1 ||
                                    lowerTxt.indexOf('blocked') !== -1 ||
                                    lowerTxt.indexOf('limit') !== -1
                                ) {
                                    return false;
                                }
                                var mentionsBirth = (
                                    lowerTxt.indexOf('birthday') !== -1 ||
                                    lowerTxt.indexOf('date of birth') !== -1 ||
                                    lowerTxt.indexOf('birth date') !== -1 ||
                                    lowerTxt.indexOf('dob') !== -1 ||
                                    lowerTxt.indexOf('age requirement') !== -1 ||
                                    lowerTxt.indexOf('old enough') !== -1 ||
                                    lowerTxt.indexOf('too young') !== -1 ||
                                    lowerTxt.indexOf('জন্ম তারিখ') !== -1 ||
                                    lowerTxt.indexOf('জন্মদিন') !== -1 ||
                                    lowerTxt.indexOf('বয়স') !== -1 ||
                                    lowerTxt.indexOf('বয়স') !== -1
                                );
                                var mentionsWrongInfo = (
                                    lowerTxt.indexOf('wrong info') !== -1 ||
                                    lowerTxt.indexOf('real info') !== -1 ||
                                    lowerTxt.indexOf('valid date') !== -1 ||
                                    lowerTxt.indexOf('সঠিক') !== -1 ||
                                    lowerTxt.indexOf('ভুল') !== -1
                                );
                                return mentionsBirth || (birthdayVisible && mentionsWrongInfo);
                            }

                            function findBirthdayBodyErrorPattern(lowerBody, birthdayVisible) {
                                if (!lowerBody) return null;
                                var explicitDobErrors = [
                                    'real birthday',
                                    'real date of birth',
                                    'valid birthday',
                                    'valid date of birth',
                                    'valid birth date',
                                    'birthday is invalid',
                                    'choose a valid birthday',
                                    'entered the wrong info',
                                    'age requirement',
                                    'old enough',
                                    'too young',
                                    'minimum age',
                                    'সঠিক জন্ম তারিখ',
                                    'ভুল জন্ম'
                                ];
                                for (var i = 0; i < explicitDobErrors.length; i++) {
                                    if (lowerBody.indexOf(explicitDobErrors[i]) !== -1) {
                                        return explicitDobErrors[i];
                                    }
                                }
                                if (birthdayVisible) {
                                    var contextualErrors = [
                                        'wrong info',
                                        'valid date',
                                        'invalid date',
                                        'select a valid',
                                        'enter a valid'
                                    ];
                                    for (var j = 0; j < contextualErrors.length; j++) {
                                        if (lowerBody.indexOf(contextualErrors[j]) !== -1) {
                                            return contextualErrors[j];
                                        }
                                    }
                                }
                                return null;
                            }

                            function fixBirthdayAndRetryNext(reason) {
                                window._rchubBirthdayRetries = (window._rchubBirthdayRetries || 0) + 1;
                                if (window._rchubBirthdayRetries > 5) {
                                    failNow(reason || 'Date of birth rejected');
                                    return;
                                }
                                window._rchubPauseErrorUntil = Date.now() + 2600;
                                pickNewAdultDob();
                                window._rchubBirthdaySubmitted = false;
                                lastActionTime = 0;
                                var applied = applyBirthdayValues(true);
                                var nextBtn = findNextButton();
                                if (applied && nextBtn) {
                                    window._rchubBirthdaySubmitted = true;
                                    setTimeout(function() { triggerClick(nextBtn); }, 450);
                                }
                            }

                            function inspectOutcome() {
                                if (window._rchubResultLocked) return;
                                tickCount++;
                                try {
                                    var href = (window.location && window.location.href ? window.location.href : '').toLowerCase();
                                    var inIdentifyStage = !!(window._rchubIsIdentifyMode || href.indexOf('/login/identify') !== -1 || href.indexOf('/recover') !== -1);

                                    if (!inIdentifyStage) {
                                        var ck = document.cookie || '';
                                        if (/(?:^|;\s*)c_user=([1-9]\d*)/.test(ck)) {
                                            window._rchubResultLocked = true;
                                            if (window.RchubBridge) window.RchubBridge.checkCookies();
                                            return;
                                        }
                                        if ((window._rchubSignUpClicked || tickCount % 2 === 0) && window.RchubBridge) {
                                            window.RchubBridge.checkCookies();
                                        }

                                        // Fatal full-page error screens (e.g. "Sorry, something went wrong. Try Again") with no active form inputs
                                        if (!hasVisibleFormInput()) {
                                            var quickRaw = getReadableText(document);
                                            var quickLower = quickRaw.replace(/[\u2018\u2019\u02BC]/g, "'").replace(/\s+/g, ' ').toLowerCase();
                                            var quickTitle = (document.title || '').replace(/\s+/g, ' ').trim();
                                            var quickTitleLower = quickTitle.toLowerCase();
                                            if (
                                                quickTitleLower === 'error' ||
                                                quickTitleLower.indexOf('something went wrong') !== -1 ||
                                                quickTitleLower.indexOf('account disabled') !== -1 ||
                                                quickTitleLower.indexOf('suspended') !== -1 ||
                                                quickTitleLower.indexOf('temporarily unavailable') !== -1
                                            ) {
                                                failNow(quickTitle);
                                                return;
                                            }
                                            var instantFatalPats = [
                                                'sorry, something went wrong',
                                                'sorry something went wrong',
                                                'something went wrong',
                                                'there was a problem',
                                                'we ran into a problem',
                                                'your account has been disabled',
                                                'account has been disabled',
                                                'account disabled',
                                                'your account has been suspended',
                                                'account has been suspended',
                                                'temporarily blocked',
                                                'temporarily restricted',
                                                'temporarily unavailable',
                                                'rate limit',
                                                'account limit',
                                                'daily limit',
                                                'limit reached',
                                                'limit exceeded',
                                                "couldn't create",
                                                'could not create',
                                                'unable to create',
                                                'error creating',
                                                'কিছু ভুল হয়েছে',
                                                'কিছু একটা সমস্যা হয়েছে'
                                            ];
                                            for (var ifp = 0; ifp < instantFatalPats.length; ifp++) {
                                                if (quickLower.indexOf(instantFatalPats[ifp]) !== -1) {
                                                    failNow(extractMatchedLine(quickRaw, instantFatalPats[ifp]));
                                                    return;
                                                }
                                            }
                                        }
                                    }

                                    // Skip stale error text briefly while replacing input and clicking Next
                                    if (window._rchubWaitingNewNumber || Date.now() < (window._rchubPauseErrorUntil || 0)) {
                                        return;
                                    }

                                    if (inIdentifyStage) {
                                        var idRawBody = getReadableText(document);
                                        var idBody = idRawBody.replace(/[\u2018\u2019\u02BC]/g, "'").replace(/\s+/g, ' ').toLowerCase();

                                        // Identify stage fatal blocks / limits
                                        if (href.indexOf('/checkpoint/') !== -1 || href.indexOf('/disabled') !== -1 || href.indexOf('error_code=') !== -1) {
                                            failNow('Account checkpoint / restricted');
                                            return;
                                        }
                                        var idHardBlocks = [
                                            'temporarily blocked',
                                            'temporarily restricted',
                                            'action blocked',
                                            'blocked from',
                                            'too many requests',
                                            'too many attempts',
                                            "you've tried too many",
                                            "you can't use this feature",
                                            'rate limit',
                                            'account limit',
                                            'daily limit',
                                            'reached the limit',
                                            'reached a limit',
                                            'we limit',
                                            'limit how often',
                                            'limit reached',
                                            'limit exceeded',
                                            'slow down',
                                            'লিমিট',
                                            'সীমা',
                                            'সীমা অতিক্রম',
                                            'সাময়িকভাবে ব্লক'
                                        ];
                                        for (var hb = 0; hb < idHardBlocks.length; hb++) {
                                            if (idBody.indexOf(idHardBlocks[hb]) !== -1) {
                                                failNow(extractMatchedLine(idRawBody, idHardBlocks[hb]));
                                                return;
                                            }
                                        }
                                        if (/\blimit\b/.test(idBody)) {
                                            failNow(extractMatchedLine(idRawBody, 'limit'));
                                            return;
                                        }

                                        // If Search redirected directly to registration (/reg/ or /r.php) -> Fresh Number
                                        if (window._rchubIdentifySearchSubmitted && (href.indexOf('/reg') !== -1 || href.indexOf('/r.php') !== -1)) {
                                            window._rchubResultLocked = true;
                                            if (window.RchubBridge) {
                                                window.RchubBridge.onIdentifyFreshNumber();
                                            }
                                            return;
                                        }

                                        // Check No Search Results / Doesn't Match Any Account -> Fresh Number (unused on Facebook)
                                        var freshPatterns = [
                                            'no search results',
                                            'did not return any results',
                                            'search did not return',
                                            "doesn't match an account",
                                            'does not match an account',
                                            "doesn't match any account",
                                            'does not match any account',
                                            'please try again or create an account',
                                            'or create an account',
                                            "couldn't find your account",
                                            'could not find your account',
                                            "couldn't find an account",
                                            'could not find an account',
                                            'no account found',
                                            'account not found',
                                            'no account matches',
                                            'did not match any account',
                                            'try again with other information',
                                            'try again with another',
                                            'কোনো অনুসন্ধান ফলাফল',
                                            'অনুসন্ধান ফলাফল নেই',
                                            'ফলাফল পাওয়া যায়নি',
                                            'অ্যাকাউন্ট খুঁজে পাওয়া যায়নি',
                                            'খুঁজে পাওয়া যায়নি',
                                            'কোনো অ্যাকাউন্ট নেই',
                                            'কোনো অ্যাকাউন্ট পাওয়া যায়নি',
                                            'কোনো অ্যাকাউন্টের সাথে মেলেনি',
                                            'ফলাফল নেই'
                                        ];
                                        for (var np = 0; np < freshPatterns.length; np++) {
                                            if (idBody.indexOf(freshPatterns[np]) !== -1) {
                                                window._rchubResultLocked = true;
                                                if (window.RchubBridge) {
                                                    window.RchubBridge.onIdentifyFreshNumber();
                                                }
                                                return;
                                            }
                                        }

                                        // Check Account Found -> Clear web, reload identify, request new number
                                        var hasRecoverDom = !!(
                                            document.querySelector('input[name="recover_method"], button[name="reset_action"], input[name="reset_action"], a[href*="/recover/initiate"]')
                                        );
                                        var isRecoverUrl = (
                                            href.indexOf('/recover') !== -1 ||
                                            href.indexOf('/account_recovery') !== -1 ||
                                            href.indexOf('ctx=recover') !== -1
                                        );
                                        var accountFoundPatterns = [
                                            'reset your password',
                                            'we found your account',
                                            'found your account',
                                            'send code via',
                                            'try another way',
                                            'this is my account',
                                            'not you?',
                                            'is this your account',
                                            'choose your account',
                                            'select your account',
                                            'log in with password',
                                            'enter your password to log in',
                                            'get a code',
                                            'choose a way to log in',
                                            'আপনার পাসওয়ার্ড রিসেট',
                                            'পাসওয়ার্ড রিসেট করুন',
                                            'অ্যাকাউন্ট পাওয়া গেছে',
                                            'পাওয়া গেছে',
                                            'কোড পাঠান',
                                            'এটি আমার অ্যাকাউন্ট',
                                            'আপনি নন',
                                            'অন্যভাবে চেষ্টা করুন'
                                        ];
                                        var foundByText = false;
                                        for (var af = 0; af < accountFoundPatterns.length; af++) {
                                            if (idBody.indexOf(accountFoundPatterns[af]) !== -1) {
                                                foundByText = true;
                                                break;
                                            }
                                        }
                                        if (hasRecoverDom || isRecoverUrl || foundByText) {
                                            window._rchubResultLocked = true;
                                            window._rchubWaitingNewNumber = true;
                                            if (window.RchubBridge) {
                                                window.RchubBridge.onIdentifyAccountFound();
                                            }
                                            return;
                                        }

                                        // Invalid number on Identify -> fail immediately with reason
                                        for (var ipId = 0; ipId < invalidNumberPatterns.length; ipId++) {
                                            if (idBody.indexOf(invalidNumberPatterns[ipId]) !== -1) {
                                                failNow(extractMatchedLine(idRawBody, invalidNumberPatterns[ipId]));
                                                return;
                                            }
                                        }

                                        // During checking, if "try again" / temporary problem occurs -> change number and re-check (no error)
                                        var idRetryPatterns = [
                                            'please try again',
                                            'try again later',
                                            'try again',
                                            'something went wrong',
                                            'there was a problem',
                                            'having trouble',
                                            'unable to process',
                                            'আবার চেষ্টা করুন',
                                            'পরে চেষ্টা করুন',
                                            'সমস্যা হয়েছে'
                                        ];
                                        for (var rp = 0; rp < idRetryPatterns.length; rp++) {
                                            if (idBody.indexOf(idRetryPatterns[rp]) !== -1) {
                                                window._rchubResultLocked = true;
                                                window._rchubWaitingNewNumber = true;
                                                if (window.RchubBridge) {
                                                    window.RchubBridge.onIdentifyAccountFound();
                                                }
                                                return;
                                            }
                                        }

                                        // Check Create Account prompt/text after search submitted -> No account exists, stop checking & use number
                                        if (window._rchubIdentifySearchSubmitted) {
                                            var createAccountPatterns = [
                                                'create account',
                                                'create new account',
                                                'create a new account',
                                                'create an account',
                                                'want to create an account',
                                                'অ্যাকাউন্ট তৈরি',
                                                'নতুন অ্যাকাউন্ট তৈরি',
                                                'নতুন অ্যাকাউন্ট'
                                            ];
                                            var matchedCreateText = false;
                                            for (var cp = 0; cp < createAccountPatterns.length; cp++) {
                                                if (idBody.indexOf(createAccountPatterns[cp]) !== -1) {
                                                    matchedCreateText = true;
                                                    break;
                                                }
                                            }
                                            if (matchedCreateText) {
                                                var curCreateCount = (idBody.match(/create\s+(?:a\s+|new\s+)?account|অ্যাকাউন্ট\s*তৈরি|নতুন\s*অ্যাকাউন্ট/g) || []).length;
                                                var hasSearchBtnNow = !!findIdentifySearchButton();
                                                var noFindHeading = idBody.indexOf('find your account') === -1 && idBody.indexOf('অ্যাকাউন্ট খুঁজুন') === -1;
                                                var increasedCreate = curCreateCount > (window._rchubBlankCreateCount || 0);
                                                if (noFindHeading || !hasSearchBtnNow || increasedCreate || !window._rchubHadCreateOnBlank) {
                                                    window._rchubResultLocked = true;
                                                    if (window.RchubBridge) {
                                                        window.RchubBridge.onIdentifyFreshNumber();
                                                    }
                                                    return;
                                                }
                                            }
                                        }

                                        // Other red errors on Identify (run only when body changes to keep browser smooth)
                                        if (idBody !== window._rchubLastIdCheckedBody) {
                                            window._rchubLastIdCheckedBody = idBody;
                                            var idRedErr = findRedErrorIndicatorReason();
                                            if (idRedErr) {
                                                var lowerIdRed = idRedErr.toLowerCase();
                                                if (
                                                    lowerIdRed.indexOf('limit') !== -1 ||
                                                    lowerIdRed.indexOf('block') !== -1 ||
                                                    lowerIdRed.indexOf('disabled') !== -1 ||
                                                    lowerIdRed.indexOf('invalid') !== -1 ||
                                                    lowerIdRed.indexOf('লিমিট') !== -1 ||
                                                    lowerIdRed.indexOf('সীমা') !== -1
                                                ) {
                                                    failNow(idRedErr);
                                                } else {
                                                    window._rchubResultLocked = true;
                                                    window._rchubWaitingNewNumber = true;
                                                    if (window.RchubBridge) {
                                                        window.RchubBridge.onIdentifyAccountFound();
                                                    }
                                                }
                                                return;
                                            }
                                        }
                                        return;
                                    }

                                    var otpVisible = !!findVisibleInput('input[name="code"], input[name="n"], input[autocomplete="one-time-code"], input[name*="code" i], input[placeholder*="code" i], input[placeholder*="কোড"]');
                                    if (!otpVisible && (href.indexOf('/checkpoint/') !== -1 || href.indexOf('/disabled') !== -1 || href.indexOf('error_code=') !== -1)) {
                                        failNow('Account checkpoint / restricted');
                                        return;
                                    }

                                    var pageTitle = (document.title || '').replace(/\s+/g, ' ').trim();
                                    var lowerTitle = pageTitle.toLowerCase();
                                    if (
                                        lowerTitle === 'error' ||
                                        lowerTitle.indexOf('something went wrong') !== -1 ||
                                        lowerTitle.indexOf('page not found') !== -1 ||
                                        lowerTitle.indexOf('account disabled') !== -1 ||
                                        lowerTitle.indexOf('suspended') !== -1 ||
                                        lowerTitle.indexOf('limit') !== -1
                                    ) {
                                        failNow(pageTitle);
                                        return;
                                    }

                                    var birthdayVisible = hasBirthdayControlsVisible();

                                    // Check alert/error banners first
                                    var alerts = document.querySelectorAll('[role="alert"], [data-sigil*="error"], #reg_error, #reg_error_inner, ._585n, .uiBoxRed, [class*="error" i], [aria-live="assertive"]');
                                    for (var a = 0; a < alerts.length; a++) {
                                        if (!isVisible(alerts[a])) continue;
                                        var alertTxt = (alerts[a].innerText || alerts[a].textContent || '').replace(/\s+/g, ' ').trim();
                                        if (!alertTxt || alertTxt.length < 4 || alertTxt.length > 600) continue;
                                        var lowerAlert = alertTxt.replace(/[\u2018\u2019\u02BC]/g, "'").toLowerCase();

                                        // Birthday / Date of Birth prompt -> fix DOB & auto-click Next (unless fatal error/limit/try-again)
                                        if (isBirthdayAlertBanner(lowerAlert, birthdayVisible)) {
                                            fixBirthdayAndRetryNext(alertTxt.slice(0, 140));
                                            return;
                                        }

                                        // Any visible alert/error banner (limit, invalid number, try again, error, etc.) -> fail immediately with reason
                                        failNow(alertTxt);
                                        return;
                                    }

                                    var rawBody = getReadableText(document);
                                    var bodyText = rawBody.replace(/[\u2018\u2019\u02BC]/g, "'").replace(/\s+/g, ' ').toLowerCase();
                                    if (bodyText) {
                                        var dobBodyPat = findBirthdayBodyErrorPattern(bodyText, birthdayVisible);
                                        if (dobBodyPat && bodyText.indexOf('try again') === -1 && bodyText.indexOf('something went wrong') === -1 && bodyText.indexOf('limit') === -1) {
                                            fixBirthdayAndRetryNext(extractMatchedLine(rawBody, dobBodyPat));
                                            return;
                                        }
                                        for (var ip = 0; ip < invalidNumberPatterns.length; ip++) {
                                            if (bodyText.indexOf(invalidNumberPatterns[ip]) !== -1) {
                                                failNow(extractMatchedLine(rawBody, invalidNumberPatterns[ip]));
                                                return;
                                            }
                                        }
                                        for (var fp = 0; fp < failPatterns.length; fp++) {
                                            if (bodyText.indexOf(failPatterns[fp]) !== -1) {
                                                if (findBirthdayBodyErrorPattern(failPatterns[fp], birthdayVisible)) {
                                                    fixBirthdayAndRetryNext(extractMatchedLine(rawBody, failPatterns[fp]));
                                                    return;
                                                }
                                                failNow(extractMatchedLine(rawBody, failPatterns[fp]));
                                                return;
                                            }
                                        }
                                        if (/\b(?:limit|error|failed|blocked)\b/.test(bodyText)) {
                                            var errWordMatch = /\b(?:limit|error|failed|blocked)\b/.exec(bodyText);
                                            failNow(extractMatchedLine(rawBody, errWordMatch ? errWordMatch[0] : 'error'));
                                            return;
                                        }
                                    }

                                    // Check any red error text, red border, red SVG/icon, or aria-invalid element (only when body changed)
                                    if (bodyText !== window._rchubLastRegCheckedBody) {
                                        window._rchubLastRegCheckedBody = bodyText;
                                        var redReason = findRedErrorIndicatorReason();
                                        if (redReason) {
                                            failNow(redReason);
                                            return;
                                        }
                                    }
                                } catch (e) {}
                            }

                            window._rchubInspectNow = function() {
                                inspectOutcome();
                                if (!window._rchubResultLocked) {
                                    runAutoSteps();
                                }
                            };

                            // Run once immediately and then periodically to catch SPA transitions, cookies, and errors
                            window._rchubInspectNow();
                            window._rchubMainInterval = setInterval(function() {
                                if (window._rchubResultLocked && !window._rchubWaitingNewNumber) {
                                    return;
                                }
                                if (window._rchubInspectNow) window._rchubInspectNow();
                            }, 1050);
                        })();
                    """.trimIndent()
            view.evaluateJavascript(js, null)
        }

        var lastReportedProgress = -1
        var lastReportedUrl: String? = null
        var lastReportedLoading: Boolean? = null
        var lastInjectedProgressUrl: String? = null
        var lastCookieCheckAtMs = 0L

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val now = System.currentTimeMillis()
                val curUrl = view?.url
                if (!isIdentifyStage() && (newProgress >= 50 || now - lastCookieCheckAtMs >= 500L)) {
                    lastCookieCheckAtMs = now
                    val (fullCookie, cUser) = extractFacebookCookies(tabCookieManager)
                    if (!cUser.isNullOrBlank()) {
                        onAccountCreated(tabId, cUser, fullCookie)
                    }
                }
                if (newProgress >= 75 && curUrl != null && curUrl != lastInjectedProgressUrl) {
                    lastInjectedProgressUrl = curUrl
                    injectRunner(view, curUrl)
                }
                val isLoadingNow = newProgress < 100
                if (
                    curUrl != lastReportedUrl ||
                    isLoadingNow != lastReportedLoading ||
                    newProgress >= 95 ||
                    (newProgress - lastReportedProgress) >= 25
                ) {
                    lastReportedUrl = curUrl
                    lastReportedLoading = isLoadingNow
                    lastReportedProgress = newProgress
                    onUpdateState(
                        tabId,
                        curUrl,
                        view?.title,
                        newProgress,
                        isLoadingNow,
                        view?.canGoBack(),
                        view?.canGoForward()
                    )
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val cleanTitle = title?.trim().orEmpty()
                val lowerTitle = cleanTitle.lowercase()
                if (!isIdentifyStage() && (
                        lowerTitle == "error" ||
                            lowerTitle.contains("something went wrong") ||
                            lowerTitle.contains("account disabled") ||
                            lowerTitle.contains("suspended") ||
                            lowerTitle.contains("temporarily unavailable")
                        )
                ) {
                    onAccountFailed(tabId, cleanTitle)
                }
                onUpdateState(tabId, view?.url, title, null, null, view?.canGoBack(), view?.canGoForward())
            }
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !(url.startsWith("https://") || url.startsWith("http://"))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                lastInjectedProgressUrl = null
                lastReportedProgress = 10
                lastReportedUrl = url
                lastReportedLoading = true
                if (!isIdentifyStage()) {
                    val (fullCookie, cUser) = extractFacebookCookies(tabCookieManager)
                    if (!cUser.isNullOrBlank()) {
                        onAccountCreated(tabId, cUser, fullCookie)
                    }
                }
                onUpdateState(tabId, url, view?.title, 10, true, view?.canGoBack(), view?.canGoForward())
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val (_, cUser) = extractFacebookCookies(tabCookieManager)
                    if (isIdentifyStage() || cUser.isNullOrBlank()) {
                        val desc = error?.description?.toString()?.takeIf { it.isNotBlank() } ?: "Page load error"
                        onAccountFailed(tabId, desc)
                    }
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                    val (_, cUser) = extractFacebookCookies(tabCookieManager)
                    if (isIdentifyStage() || cUser.isNullOrBlank()) {
                        onAccountFailed(tabId, "HTTP ${errorResponse?.statusCode}")
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                tabCookieManager.flush()
                if (!isIdentifyStage()) {
                    val (fullCookie, cUser) = extractFacebookCookies(tabCookieManager)
                    if (!cUser.isNullOrBlank()) {
                        onAccountCreated(tabId, cUser, fullCookie)
                    } else if (url != null && (url.contains("account_disabled", ignoreCase = true) || url.contains("/checkpoint/disabled", ignoreCase = true))) {
                        onAccountFailed(tabId, "Account disabled")
                    }
                }
                onUpdateState(tabId, url, view?.title, 100, false, view?.canGoBack(), view?.canGoForward())
                injectRunner(view, url)
                view?.postDelayed(
                    { view.evaluateJavascript("if (window._rchubInspectNow) window._rchubInspectNow();", null) },
                    1200L
                )
                view?.postDelayed(
                    { view.evaluateJavascript("if (window._rchubInspectNow) window._rchubInspectNow();", null) },
                    2500L
                )
            }
        }

        val staggerDelayMs = ((browserSlot - 1).coerceAtLeast(0) * 180L)
        if (clearProfileOnCreate && isolatedCtx.profileName != null) {
            clearCache(false)
            clearHistory()
            clearFormData()
            clearCookiesAndRun(tabCookieManager, isolatedCtx.webStorage, this) {
                if (staggerDelayMs > 0L) {
                    postDelayed({ loadUrl(initialUrl) }, staggerDelayMs)
                } else {
                    loadUrl(initialUrl)
                }
            }
        } else {
            if (staggerDelayMs > 0L) {
                postDelayed({ loadUrl(initialUrl) }, staggerDelayMs)
            } else {
                loadUrl(initialUrl)
            }
        }
    }
}

fun handleWebViewCommand(
    cmd: WebViewCommand,
    webViewPool: MutableMap<Int, WebView>,
    clipboard: ClipboardManager,
    onCopyMessage: (String) -> Unit
) {
    when (cmd) {
        is WebViewCommand.GoBack -> {
            webViewPool[cmd.tabId]?.let { if (it.canGoBack()) it.goBack() }
        }
        is WebViewCommand.GoForward -> {
            webViewPool[cmd.tabId]?.let { if (it.canGoForward()) it.goForward() }
        }
        is WebViewCommand.Reload -> {
            webViewPool[cmd.tabId]?.reload()
        }
        is WebViewCommand.LoadUrl -> {
            webViewPool[cmd.tabId]?.loadUrl(cmd.url)
        }
        is WebViewCommand.ClearCookiesAndReload -> {
            webViewPool[cmd.tabId]?.apply {
                val isolatedCtx = webViewIsolationMap[this]
                val cm = isolatedCtx?.cookieManager ?: CookieManager.getInstance()
                clearCache(false)
                clearHistory()
                clearFormData()
                clearCookiesAndRun(cm, isolatedCtx?.webStorage, this) {
                    loadUrl(cmd.url)
                }
            }
        }
        is WebViewCommand.ClearTabAndLoadUrl -> {
            webViewPool[cmd.tabId]?.apply {
                val isolatedCtx = webViewIsolationMap[this]
                stopLoading()
                evaluateJavascript(
                    """
                    (function() {
                        window._rchubResultLocked = true;
                        window._rchubAutoRunning = false;
                        window._rchubWaitingNewNumber = false;
                        window._rchubAllocatedPhone = null;
                        window._rchubPhoneSubmittedFor = null;
                        window._rchubIdentifySubmittedFor = null;
                        window._rchubIdentifySearchSubmitted = false;
                        window._rchubHadCreateOnBlank = false;
                        window._rchubBlankCreateCount = 0;
                        window._rchubBirthdaySubmitted = false;
                        window._rchubGenderSubmitted = false;
                        window._rchubPassSubmittedFor = null;
                        window._rchubSignUpClicked = false;
                        window._rchubWaitingProxyForSignUp = false;
                        window._rchubPendingSignUpBtn = null;
                        window._rchubOtpSubmittedFor = null;
                        window._rchubOtp = null;
                        try { localStorage.clear(); } catch(e) {}
                        try { sessionStorage.clear(); } catch(e) {}
                        try {
                            document.cookie.split(';').forEach(function(c) {
                                var eq = c.indexOf('=');
                                var name = (eq > -1 ? c.substr(0, eq) : c).trim();
                                if (name && name !== 'c_user' && name !== 'xs') {
                                    document.cookie = name + '=;expires=Thu, 01 Jan 1970 00:00:00 GMT;path=/;domain=.facebook.com';
                                    document.cookie = name + '=;expires=Thu, 01 Jan 1970 00:00:00 GMT;path=/';
                                }
                            });
                        } catch(e) {}
                    })();
                    """.trimIndent(),
                    null
                )
                clearCache(false)
                clearHistory()
                clearFormData()
                if (isolatedCtx?.profileName != null) {
                    clearCookiesAndRun(isolatedCtx.cookieManager, isolatedCtx.webStorage, this) {
                        loadUrl(cmd.url)
                    }
                } else if (cmd.clearGlobalCookies) {
                    clearCookiesAndRun(CookieManager.getInstance(), WebStorage.getInstance(), this) {
                        loadUrl(cmd.url)
                    }
                } else {
                    loadUrl(cmd.url)
                }
            }
        }
        is WebViewCommand.DestroyTab -> {
            webViewPool.remove(cmd.tabId)?.apply {
                webViewIsolationMap.remove(this)
                (parent as? ViewGroup)?.removeView(this)
                stopLoading()
                destroy()
            }
        }
        is WebViewCommand.FillPassword -> {
            val escaped = JSONObject.quote(cmd.password)
            val js = """
                (function() {
                    var val = $escaped;
                    window._rchubPassword = val;
                    window._rchubPassSubmittedFor = null;
                    window._rchubSignUpClicked = false;
                    var candidates = document.querySelectorAll('input[type="password"], input[name="reg_passwd__"], input[autocomplete="new-password"], input[name*="passwd" i], input[name*="pass" i], input[id*="pass" i], input[placeholder*="password" i], input[placeholder*="পাসওয়ার্ড"], input[placeholder*="পাসওয়ার্ড"], input[aria-label*="password" i], input[aria-label*="পাসওয়ার্ড"], input[aria-label*="পাসওয়ার্ড"]');
                    var target = null;
                    for (var i = 0; i < candidates.length; i++) {
                        var el = candidates[i];
                        if (el.offsetParent !== null || el.getClientRects().length > 0) {
                            target = el;
                            break;
                        }
                    }
                    if (!target && document.activeElement && (document.activeElement.tagName === 'INPUT' || document.activeElement.tagName === 'TEXTAREA')) {
                        target = document.activeElement;
                    }
                    if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA') && val) {
                        var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                        setter.call(target, val);
                        target.dispatchEvent(new Event('input', { bubbles: true }));
                        target.dispatchEvent(new Event('change', { bubbles: true }));
                        return true;
                    }
                    return false;
                })();
            """.trimIndent()
            webViewPool[cmd.tabId]?.evaluateJavascript(js, null)
            if (cmd.copyToClipboard) {
                clipboard.setText(AnnotatedString(cmd.password))
                onCopyMessage("Password copied & filled")
            }
        }
        is WebViewCommand.FillPhone -> {
            val escaped = JSONObject.quote(cmd.phone)
            val js = """
                (function() {
                    var val = $escaped;
                    window._rchubAllocatedPhone = val;
                    window._rchubPhoneSubmittedFor = null;
                    window._rchubIdentifySubmittedFor = null;
                    window._rchubIdentifySearchSubmitted = false;
                    window._rchubHadCreateOnBlank = false;
                    window._rchubBlankCreateCount = 0;
                    window._rchubWaitingNewNumber = false;
                    window._rchubResultLocked = false;
                    window._rchubPauseErrorUntil = Date.now() + 2600;
                    var candidates = document.querySelectorAll('input[name="email"], input[id="identify_email"], input[type="tel"], input[name="reg_email__"], input[name="reg_email"], input[name*="contact"], input[name*="phone"], input[id="contact_point"], input[placeholder*="mobile" i], input[placeholder*="phone" i], input[placeholder*="নম্বর" i], input[aria-label*="mobile" i], input[aria-label*="phone" i], input[aria-label*="নম্বর" i]');
                    var target = null;
                    for (var i = 0; i < candidates.length; i++) {
                        if (candidates[i].offsetParent !== null || candidates[i].getClientRects().length > 0) {
                            target = candidates[i];
                            break;
                        }
                    }
                    if (target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA')) {
                        var proto = target.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                        var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
                        if (setter) setter.call(target, val); else target.value = val;
                        target.dispatchEvent(new Event('input', { bubbles: true }));
                        target.dispatchEvent(new Event('change', { bubbles: true }));
                        return true;
                    }
                    return false;
                })();
            """.trimIndent()
            webViewPool[cmd.tabId]?.evaluateJavascript(js, null)
            if (cmd.copyToClipboard) {
                clipboard.setText(AnnotatedString(cmd.phone))
                onCopyMessage("Number copied & filled")
            }
        }
        is WebViewCommand.FillOtp -> {
            val escaped = JSONObject.quote(cmd.otp)
            val js = """
                (function() {
                    var val = $escaped;
                    window._rchubOtp = val;
                    window._rchubOtpSubmittedFor = null;
                    var candidates = document.querySelectorAll('input[name="code"], input[name="n"], input[autocomplete="one-time-code"], input[name*="code" i], input[id*="code" i], input[placeholder*="code" i], input[placeholder*="কোড"]');
                    for (var i = 0; i < candidates.length; i++) {
                        var el = candidates[i];
                        if (el.offsetParent !== null || el.getClientRects().length > 0) {
                            var setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                            setter.call(el, val);
                            el.dispatchEvent(new Event('input', { bubbles: true }));
                            el.dispatchEvent(new Event('change', { bubbles: true }));
                            return true;
                        }
                    }
                    return false;
                })();
            """.trimIndent()
            webViewPool[cmd.tabId]?.evaluateJavascript(js, null)
        }
        is WebViewCommand.ProceedSignUpClick -> {
            webViewPool[cmd.tabId]?.evaluateJavascript(
                "if (window._rchubConfirmSignUpClick) { window._rchubConfirmSignUpClick(); }",
                null
            )
        }
    }
}

@Immutable
data class WebHostTabEntry(
    val tabId: Int,
    val browserSlot: Int,
    val initialUrl: String
)

@Composable
fun HiddenWebViewHost(
    hostEntries: List<WebHostTabEntry>,
    getLiveTabSession: (Int) -> WebTabSession?,
    getLivePassword: () -> String,
    webViewPool: MutableMap<Int, WebView>,
    onUpdateTabWebState: (
        tabId: Int,
        url: String?,
        title: String?,
        progress: Int?,
        isLoading: Boolean?,
        canGoBack: Boolean?,
        canGoForward: Boolean?
    ) -> Unit,
    onAccountCreated: (tabId: Int, cUser: String, fullCookie: String) -> Unit,
    onAccountFailed: (tabId: Int, reason: String) -> Unit,
    onInvalidNumber: (tabId: Int, reason: String) -> Unit,
    onStepStatus: (tabId: Int, status: String) -> Unit,
    onIdentifySearchSubmitted: (tabId: Int) -> Unit,
    onIdentifyFreshNumber: (tabId: Int) -> Unit,
    onIdentifyAccountFound: (tabId: Int) -> Unit,
    onBeforeSignUpClick: (tabId: Int) -> Unit
) {
    val context = LocalContext.current

    // Give each browser tab its own dedicated, non-overlapping grid space so WebViews don't stack or fight overdraw
    Box(
        modifier = Modifier
            .fillMaxSize()
            .alpha(0.01f)
    ) {
        val rows = remember(hostEntries) { hostEntries.chunked(2) }
        Column(modifier = Modifier.fillMaxSize()) {
            rows.forEach { rowEntries ->
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    rowEntries.forEach { entry ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        ) {
                            androidx.compose.runtime.key(entry.tabId) {
                                AndroidView(
                                    modifier = Modifier.fillMaxSize(),
                                    factory = { ctx ->
                                        FrameLayout(ctx).apply {
                                            layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                        }
                                    },
                                    update = { container ->
                                        val webView = webViewPool.getOrPut(entry.tabId) {
                                            createConfiguredWebView(
                                                context = context,
                                                tabId = entry.tabId,
                                                initialUrl = entry.initialUrl,
                                                browserSlot = entry.browserSlot,
                                                getAllocatedPhone = {
                                                    getLiveTabSession(entry.tabId)?.allocatedNumber?.let {
                                                        it.fullNumber.ifBlank { "+${it.noPlusNumber}" }
                                                    }
                                                },
                                                getPassword = getLivePassword,
                                                isIdentifyStage = { getLiveTabSession(entry.tabId)?.isIdentifyStage == true },
                                                isIdentifySearchSubmitted = { getLiveTabSession(entry.tabId)?.isIdentifySearchSubmitted == true },
                                                onAccountCreated = onAccountCreated,
                                                onAccountFailed = onAccountFailed,
                                                onInvalidNumber = onInvalidNumber,
                                                onStepStatus = onStepStatus,
                                                onIdentifySearchSubmitted = onIdentifySearchSubmitted,
                                                onIdentifyFreshNumber = onIdentifyFreshNumber,
                                                onIdentifyAccountFound = onIdentifyAccountFound,
                                                onBeforeSignUpClick = onBeforeSignUpClick,
                                                onUpdateState = onUpdateTabWebState
                                            )
                                        }
                                        if (container.childCount != 1 || container.getChildAt(0) !== webView) {
                                            (webView.parent as? ViewGroup)?.removeView(webView)
                                            container.removeAllViews()
                                            container.addView(
                                                webView,
                                                FrameLayout.LayoutParams(
                                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                                    ViewGroup.LayoutParams.MATCH_PARENT
                                                )
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
