package com.tollwall.sdk

import android.app.Activity
import android.os.Bundle

/**
 * Receives the deep link a web checkout returns to and hands it to [Tollwall.handleDeepLink].
 * It shows nothing and finishes at once.
 *
 * Declare it in the app manifest with an intent filter for your return URL
 * (see [TollwallOptions.returnUrl]):
 *
 * ```xml
 * <activity android:name="com.tollwall.sdk.TollwallReturnActivity" android:exported="true">
 *     <intent-filter>
 *         <action android:name="android.intent.action.VIEW" />
 *         <category android:name="android.intent.category.DEFAULT" />
 *         <category android:name="android.intent.category.BROWSABLE" />
 *         <data android:scheme="myapp" android:host="tollwall" />
 *     </intent-filter>
 * </activity>
 * ```
 */
class TollwallReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Tollwall.handleDeepLink(intent)
        finish()
    }
}
