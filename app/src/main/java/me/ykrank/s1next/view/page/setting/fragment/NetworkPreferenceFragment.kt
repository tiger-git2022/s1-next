package me.ykrank.s1next.view.page.setting.fragment

import android.content.SharedPreferences
import android.os.Bundle
import android.text.TextUtils
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import com.github.ykrank.androidtools.util.L
import com.github.ykrank.androidtools.widget.hostcheck.BaseDns
import com.github.ykrank.androidtools.widget.hostcheck.BaseHostUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ykrank.s1next.App.Companion.appComponent
import me.ykrank.s1next.R
import me.ykrank.s1next.data.api.Api
import me.ykrank.s1next.data.pref.NetworkPreferencesManager
import me.ykrank.s1next.widget.hostcheck.AppHostUrl
import me.ykrank.s1next.widget.waf.S1WafVerifier
import me.ykrank.s1next.widget.waf.WafChallengeDetector
import javax.inject.Inject

class NetworkPreferenceFragment : BasePreferenceFragment() {

    @Inject
    lateinit var mPreferencesManager: NetworkPreferencesManager

    @Inject
    lateinit var baseHostUrl: AppHostUrl

    // Fork: 手动安全验证入口
    @Inject
    lateinit var wafVerifier: S1WafVerifier

    override fun onCreatePreferences(bundle: Bundle?, s: String?) {
        appComponent.inject(this)
        addPreferencesFromResource(R.xml.preference_network)

        checkForceBaseUrlSummary()
        checkForceHostIpSummary()
        findPreference<EditTextPreference>(getString(R.string.fork_fallback_forum_urls_key))?.apply {
            setOnBindEditTextListener { it.isSingleLine = false }
            setOnPreferenceChangeListener { _, value ->
                val valid = AppHostUrl.parseFallbackForumUrls(value as? String) != null
                if (!valid) Toast.makeText(context, R.string.fork_fallback_forum_urls_invalid, Toast.LENGTH_LONG).show()
                valid
            }
        }
        // Fork: 允许用户从网络设置手动打开安全验证页
        findPreference<Preference>(getString(R.string.fork_waf_verify_key))?.setOnPreferenceClickListener {
            val baseUrl = baseHostUrl.baseHttpUrl?.toString() ?: Api.BASE_URL
            wafVerifier.openManualVerification(requireContext(), WafChallengeDetector.buildVerifyUrl(baseUrl))
            true
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        if (key == getString(R.string.fork_fallback_forum_urls_key)) {
            baseHostUrl.refreshFallbackForumUrls()
        } else if (key == getString(R.string.pref_key_force_base_url) ||
            key == getString(R.string.pref_key_force_base_url_enabled)) {
            checkForceBaseUrlSummary()
            baseHostUrl.refreshBaseHostUrl()
        } else if (key == getString(R.string.pref_key_force_host_ip) ||
            key == getString(R.string.pref_key_force_host_ip_enabled)) {
            checkForceHostIpSummary()
            baseHostUrl.refreshForceHostIp()
        }
    }

    private fun checkForceBaseUrlSummary() {
        val baseUrl = mPreferencesManager.forceBaseUrl
        val key = getString(R.string.pref_key_force_base_url)
        if (baseUrl.isNullOrEmpty()) {
            findPreference<Preference>(key)?.summary = Api.BASE_URL
        } else {
            if (BaseHostUrl.checkBaseHostUrl(baseUrl) == null) {
                Toast.makeText(activity, R.string.error_force_base_url, Toast.LENGTH_SHORT).show()
            }
            findPreference<Preference>(key)?.summary = baseUrl
        }
    }

    private fun checkForceHostIpSummary() {
        val hostIp = mPreferencesManager.forceHostIp
        val key = getString(R.string.pref_key_force_host_ip)
        if (TextUtils.isEmpty(hostIp)) {
            findPreference<Preference>(key)?.summary =
                getString(R.string.pref_key_force_host_ip_default_value)
        } else {
            lifecycleScope.launch(L.report) {
                val inetAddresses = withContext(Dispatchers.IO) {
                    BaseDns.checkHostIp(hostIp)
                }
                if (inetAddresses.isEmpty()) {
                    Toast.makeText(
                        activity,
                        getString(R.string.error_force_host_ip, hostIp),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            findPreference<Preference>(key)?.summary = hostIp
        }
    }

    companion object {
        val TAG: String = NetworkPreferenceFragment::class.java.simpleName
    }
}
