package com.gw7.netbridge.contacts

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountAuthenticatorResponse
import android.app.Service
import android.content.Intent
import android.os.Bundle

class ContactsAccountService : Service() {
    override fun onBind(intent: Intent) =
        authenticator.iBinder.takeIf { intent.action == AccountManager.ACTION_AUTHENTICATOR_INTENT }

    private val authenticator by lazy {
        object : AbstractAccountAuthenticator(this) {
            override fun editProperties(response: AccountAuthenticatorResponse, accountType: String): Bundle =
                unsupported()

            override fun addAccount(response: AccountAuthenticatorResponse, accountType: String,
                                    authTokenType: String?, requiredFeatures: Array<out String>?,
                                    options: Bundle?): Bundle = unsupported()

            override fun confirmCredentials(response: AccountAuthenticatorResponse, account: Account,
                                            options: Bundle?): Bundle = unsupported()

            override fun getAuthToken(response: AccountAuthenticatorResponse, account: Account,
                                      authTokenType: String, options: Bundle?): Bundle = unsupported()

            override fun getAuthTokenLabel(authTokenType: String): String = ""

            override fun updateCredentials(response: AccountAuthenticatorResponse, account: Account,
                                           authTokenType: String?, options: Bundle?): Bundle = unsupported()

            override fun hasFeatures(response: AccountAuthenticatorResponse, account: Account,
                                     features: Array<out String>): Bundle = Bundle().apply {
                putBoolean(AccountManager.KEY_BOOLEAN_RESULT, features.isEmpty())
            }

            private fun unsupported(): Nothing = throw UnsupportedOperationException()
        }
    }
}
