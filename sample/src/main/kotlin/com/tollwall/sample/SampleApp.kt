package com.tollwall.sample

import android.app.Application
import com.tollwall.sdk.LogLevel
import com.tollwall.sdk.Tollwall
import com.tollwall.sdk.TollwallOptions

class SampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Tollwall.configure(
            context = this,
            apiKey = TEST_PUBLIC_KEY,
            options = TollwallOptions(logLevel = LogLevel.DEBUG),
        )
    }

    companion object {
        /**
         * A PUBLIC TEST key (`tw_pk_test_...`) of a demo project. Public keys are made to be
         * embedded in apps, and a test key can only make test purchases: no real charge, ever.
         * The project has two placements:
         * - `add_server`: paywall when `params.server_count >= 2`
         * - `file_transfer`: paywall when `params.size_bytes > 5242880` (5 MB)
         * Both are skipped for customers with the `pro` entitlement.
         */
        const val TEST_PUBLIC_KEY = "tw_pk_test_xpliwtdj47ufubvmcujyziyns7zypjvs"
    }
}
