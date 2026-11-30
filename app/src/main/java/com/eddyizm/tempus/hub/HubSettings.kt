package com.eddyizm.tempus.hub

import android.content.Intent
import android.text.InputType
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.eddyizm.tempus.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Wires the "Symphony Hub" settings category (keys in global_preferences.xml). */
object HubSettings {

    @JvmStatic
    fun bind(fragment: PreferenceFragmentCompat) {
        val ctx = fragment.requireContext()

        fragment.findPreference<EditTextPreference>(HubConfig.KEY_URL)?.apply {
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                p.text?.takeIf { it.isNotBlank() }
                    ?: HubConfig.defaultUrl()?.let { ctx.getString(R.string.hub_url_default_summary, it) }
                    ?: ctx.getString(R.string.hub_url_summary)
            }
        }

        fragment.findPreference<EditTextPreference>(HubConfig.KEY_TOKEN)?.apply {
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                ctx.getString(if (p.text.isNullOrBlank()) R.string.hub_token_missing else R.string.hub_token_set)
            }
            setOnPreferenceChangeListener { _, _ ->
                HubPlayQueue.flushAsync()
                true
            }
        }

        fragment.findPreference<Preference>("hub_test")?.setOnPreferenceClickListener { pref ->
            pref.summary = ctx.getString(R.string.hub_testing)
            fragment.viewLifecycleOwner.lifecycleScope.launch {
                pref.summary = try {
                    val s = HubApi.status()
                    ctx.getString(
                        R.string.hub_test_ok, s.version,
                        ctx.getString(if (s.songdrop) R.string.hub_ok else R.string.hub_down),
                        ctx.getString(
                            when (s.navidrome) {
                                true -> R.string.hub_ok
                                false -> R.string.hub_down
                                null -> R.string.hub_not_set
                            }
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ctx.getString(R.string.hub_unreachable, e.message ?: "")
                }
                HubPlayQueue.flushAsync()
            }
            true
        }

        fragment.findPreference<EditTextPreference>(HubLocalAi.KEY_URL)?.apply {
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                p.text?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.hub_ai_url_summary)
            }
        }
        fragment.findPreference<EditTextPreference>(HubLocalAi.KEY_KEY)?.apply {
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                ctx.getString(if (p.text.isNullOrBlank()) R.string.hub_ai_key_missing else R.string.hub_token_set)
            }
        }
        fragment.findPreference<EditTextPreference>(HubLocalAi.KEY_MODEL)?.apply {
            summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
                p.text?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.hub_ai_model_summary)
            }
        }

        fragment.findPreference<Preference>("hub_downloads")?.setOnPreferenceClickListener {
            fragment.startActivity(Intent(ctx, HubDownloadsActivity::class.java))
            true
        }
    }
}
