package com.nekolaska.fragments

import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import coil3.load
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentProcessBinding
import com.nekolaska.MainActivity
import com.nekolaska.apk.MySigner
import com.nekolaska.apk.identity
import com.nekolaska.apk.signingSchemeProblem
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.BuildOptions
import com.nekolaska.data.ProjectItem
import com.nekolaska.ktx.view.applyFixedFooterInsets
import com.nekolaska.ktx.view.finishPanelMotion
import com.nekolaska.ktx.view.onClick
import com.nekolaska.ktx.view.revealLoadedPanel
import com.nekolaska.widget.SkeletonShape
import com.nekolaska.widget.configureSkeleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AppProcessFragment : ProviderFragment() {
    companion object {
        private const val ARG_PROJECT = "arg_project"
        private const val ARG_TITLE = "arg_title"
        private const val ARG_PACKAGE_VERSION = "arg_package_version"
        private const val ARG_MIN_SDK = "arg_min_sdk"
        private const val ARG_TARGET_SDK = "arg_target_sdk"
        private const val STATE_SCHEMES_EXPANDED = "schemes_expanded"
        private const val STATE_ADVANCED_EXPANDED = "advanced_expanded"

        fun newInstance(project: ProjectItem, title: String, packageVersion: String, minSdk: Int, targetSdk: Int) = AppProcessFragment().apply {
            arguments = Bundle().apply {
                putParcelable(ARG_PROJECT, project)
                putString(ARG_TITLE, title)
                putString(ARG_PACKAGE_VERSION, packageVersion)
                putInt(ARG_MIN_SDK, minSdk)
                putInt(ARG_TARGET_SDK, targetSdk)
            }
        }
    }

    private val project: ProjectItem by lazy {
        @Suppress("DEPRECATION")
        requireArguments().getParcelable(ARG_PROJECT)!!
    }
    private var _binding: FragmentProcessBinding? = null
    private val binding get() = _binding!!

    private var openingReview = false
    private var schemesExpanded = false
    private var advancedExpanded = false
    private var signingSummaryJob: Job? = null
    private var baseSummaryJob: Job? = null
    private var shownBasePackage: String? = null
    private val basePreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "baseApkPackage") updateBaseLabel()
    }
    private val signingPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        val views = _binding ?: return@OnSharedPreferenceChangeListener
        signingSummaryJob?.cancel()
        views.signingIdentityInfo.finishPanelMotion()
        views.signingIdentityInfo.text = null
        if (isResumed) updateSigningLabel()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        schemesExpanded = savedInstanceState?.getBoolean(STATE_SCHEMES_EXPANDED) ?: false
        advancedExpanded = savedInstanceState?.getBoolean(STATE_ADVANCED_EXPANDED) ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SCHEMES_EXPANDED, schemesExpanded)
        outState.putBoolean(STATE_ADVANCED_EXPANDED, advancedExpanded)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentProcessBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        activity?.setTitle(R.string.title_build_options)
        openingReview = false
        updateSchemesLabel()
        "config".forPreference()?.registerOnSharedPreferenceChangeListener(basePreferenceListener)
        updateBaseLabel()
        updateSigningLabel()
    }

    override fun onPause() {
        "config".forPreference()?.unregisterOnSharedPreferenceChangeListener(basePreferenceListener)
        signingSummaryJob?.cancel()
        baseSummaryJob?.cancel()
        binding.signingIdentityLoading.root.clear()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun updateBaseLabel() {
        val views = _binding ?: return
        val context = requireContext().applicationContext
        val manager = context.packageManager
        val name = context.selectedBasePackage()
        baseSummaryJob?.cancel()
        if (shownBasePackage != name) {
            shownBasePackage = name
            views.baseRuntimeInfo.text = name
        }
        baseSummaryJob = viewLifecycleOwner.lifecycleScope.launch {
            val label = withContext(Dispatchers.IO) {
                try {
                    val info = manager.getPackageInfo(name, 0)
                    val app = info.applicationInfo
                    if (!info.splitNames.isNullOrEmpty() || !app?.splitSourceDirs.isNullOrEmpty()) {
                        context.getString(R.string.build_error_base_split, name)
                    } else {
                        val identity = info.identity()
                        val build = context.getString(R.string.workflow_project_identity, name,
                            identity.versionName ?: context.getString(R.string.build_no_version_name), identity.versionCode)
                        val appName = app?.let { manager.getApplicationLabel(it).toString() }
                        listOfNotNull(appName?.takeIf { it != name && it.isNotBlank() }, build).joinToString("\n")
                    }
                } catch (_: PackageManager.NameNotFoundException) {
                    context.getString(R.string.build_error_base_missing, name)
                } catch (_: SecurityException) {
                    context.getString(R.string.build_error_base_source, name)
                }
            }
            views.baseRuntimeInfo.text = label
        }
    }

    private fun updateSigningLabel() {
        val views = _binding ?: return
        val signer = MySigner(requireContext().applicationContext)
        signingSummaryJob?.cancel()
        val loading = views.signingIdentityLoading.root
        if (views.signingIdentityInfo.text.isEmpty() && !loading.isVisible) loading.showIfSlow()
        signingSummaryJob = viewLifecycleOwner.lifecycleScope.launch {
            val summary = try {
                val identity = withContext(Dispatchers.IO) {
                    val expected = signer.settings()
                    signer.currentCertificateSha256(expected)?.let { fingerprint ->
                        expected.config.credentials.alias to fingerprint.take(12)
                    }
                }
                if (identity == null) getString(R.string.workflow_signing_no_key)
                else getString(R.string.workflow_signing_identity_summary, identity.first, identity.second)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                getString(R.string.workflow_signing_unavailable)
            }
            val replacedPlaceholder = loading.isVisible
            loading.clear()
            views.signingIdentityInfo.text = summary
            if (replacedPlaceholder) views.signingIdentityInfo.revealLoadedPanel()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.applyFixedFooterInsets(binding.contentScroll, binding.bottomActions)

        val args = requireArguments()
        binding.projectName.text = args.getString(ARG_TITLE)
        binding.projectPackageVersion.text = args.getString(ARG_PACKAGE_VERSION)
        project.iconPath?.let { binding.projectIcon.load(it) }
        binding.baseRuntimeRow.onClick { activity<MainActivity> { openBaseSettings() } }
        binding.signingIdentityRow.onClick { activity<MainActivity> { openSigningManager() } }
        binding.signingIdentityLoading.configureSkeleton(SkeletonShape.IDENTITY, R.string.sign_loading_identity)
        MySigner.PREFS_NAME.forPreference()?.registerOnSharedPreferenceChangeListener(signingPreferenceListener)

        binding.schemesHeader.onClick {
            schemesExpanded = !schemesExpanded
            renderSchemes(animate = true)
        }
        binding.advancedHeader.onClick {
            advancedExpanded = !advancedExpanded
            renderAdvancedOptions(animate = true)
        }
        binding.deDexSwitch.setOnCheckedChangeListener { _, checked ->
            if (isResumed) binding.optionSections.beginBuildDisclosure(binding.deDexOptionsContainer)
            binding.deDexOptionsContainer.isVisible = checked
        }
        listOf(binding.chipV1, binding.chipV2, binding.chipV3, binding.chipV4).forEach { chip ->
            chip.setOnCheckedChangeListener { _, _ -> updateSchemesLabel() }
        }

        binding.startButton.onClick {
            val mainActivity = activity as? MainActivity ?: return@onClick
            if (!binding.startButton.isEnabled || openingReview || parentFragmentManager.isStateSaved || mainActivity.isFinishing) return@onClick
            openingReview = true
            binding.startButton.isEnabled = false
            val basePackage = mainActivity.selectedBasePackage()
            val title = requireArguments().getString(ARG_TITLE) ?: project.file.name
            mainActivity.setFragment(BuildExecutingFragment.newInstance(project, readOptions(), basePackage, title))
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        renderSchemes()
        renderAdvancedOptions()
        updateSchemesLabel()
        binding.deDexOptionsContainer.isVisible = binding.deDexSwitch.isChecked
    }

    private fun renderSchemes(animate: Boolean = false) = with(binding) {
        optionSections.renderBuildDisclosure(schemesHeader, schemesContent, schemesArrow, schemesExpanded, animate)
    }

    private fun renderAdvancedOptions(animate: Boolean = false) = with(binding) {
        optionSections.renderBuildDisclosure(advancedHeader, advancedContent, advancedArrow, advancedExpanded, animate)
    }

    private fun updateSchemesLabel() {
        val context = requireContext()
        val options = readOptions()
        val schemes = options.signingSchemes
        binding.schemesSummary.text = if (schemes.isEmpty()) getString(R.string.workflow_no_schemes)
            else schemes.joinToString(", ")
        val args = requireArguments()
        val minSdk = args.getInt(ARG_MIN_SDK).takeIf { args.containsKey(ARG_MIN_SDK) }
        val targetSdk = args.getInt(ARG_TARGET_SDK).takeIf { args.containsKey(ARG_TARGET_SDK) }
        // Only preflight can enforce SDK checks against the frozen project.
        val problem = signingSchemeProblem(context, options)
        val hint = problem ?: signingSchemeProblem(context, options, minSdk, targetSdk)?.let {
            getString(R.string.workflow_signing_sdk_hint, it)
        }
        binding.signingIssue.text = hint
        binding.signingIssue.isVisible = hint != null
        binding.startButton.isEnabled = !openingReview && problem == null
    }

    private fun readOptions() = with(binding) {
        BuildOptions(
            compileLua = compileSwitch.isChecked,
            deDex = deDexSwitch.isChecked,
            skipSmaliComment = skipSmaliCommentSwitch.isChecked,
            skipDexDebug = skipDexDebugSwitch.isChecked,
            keepIcon = keepIcon.isChecked,
            keepOpt = keepOpt.isChecked,
            keepAService = keepAservice.isChecked,
            keepWService = keepWservice.isChecked,
            keepLuaService = keepLuaService.isChecked,
            keepNotificationService = keepNotificationService.isChecked,
            v1 = chipV1.isChecked,
            v2 = chipV2.isChecked,
            v3 = chipV3.isChecked,
            v4 = chipV4.isChecked
        )
    }

    override fun onDestroyView() {
        MySigner.PREFS_NAME.forPreference()?.unregisterOnSharedPreferenceChangeListener(signingPreferenceListener)
        binding.optionSections.finishBuildDisclosure()
        binding.schemesArrow.animate().cancel()
        binding.advancedArrow.animate().cancel()
        binding.signingIdentityInfo.finishPanelMotion()
        super.onDestroyView()
        signingSummaryJob = null
        baseSummaryJob = null
        shownBasePackage = null
        _binding = null
    }
}
