package com.nekolaska.fragments

import android.content.SharedPreferences
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import coil3.load
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentProcessBinding
import com.nekolaska.MainActivity
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.BuildOptions
import com.nekolaska.data.ProjectItem
import com.nekolaska.ktx.view.onClick

class AppProcessFragment : ProviderFragment() {
    companion object {
        private const val ARG_PROJECT = "arg_project"
        private const val ARG_TITLE = "arg_title"
        private const val ARG_PACKAGE_VERSION = "arg_package_version"

        fun newInstance(project: ProjectItem, title: String, packageVersion: String) = AppProcessFragment().apply {
            arguments = Bundle().apply {
                putParcelable(ARG_PROJECT, project)
                putString(ARG_TITLE, title)
                putString(ARG_PACKAGE_VERSION, packageVersion)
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
    private val basePreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "baseApkPackage") updateBaseLabel()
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
        binding.startButton.isEnabled = true
        "config".forPreference()?.registerOnSharedPreferenceChangeListener(basePreferenceListener)
        updateBaseLabel()
    }

    override fun onPause() {
        "config".forPreference()?.unregisterOnSharedPreferenceChangeListener(basePreferenceListener)
        super.onPause()
    }

    private fun updateBaseLabel() {
        _binding?.baseRuntimeInfo?.text = getString(R.string.base_runtime_status, requireContext().selectedBasePackage())
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyBottomBarInsets()

        // 绑定顶部工程概览卡片
        val args = requireArguments()
        binding.projectName.text = args.getString(ARG_TITLE)
        binding.projectPackageVersion.text = args.getString(ARG_PACKAGE_VERSION)
        project.iconPath?.let { binding.projectIcon.load(it) }

        // 高级设置折叠逻辑
        var isAdvancedExpanded = false
        binding.advancedHeader.onClick {
            isAdvancedExpanded = !isAdvancedExpanded
            binding.advancedContent.visibility = if (isAdvancedExpanded) View.VISIBLE else View.GONE
            binding.advancedArrow.animate()
                .rotation(if (isAdvancedExpanded) 90f else 0f)
                .setDuration(200)
                .start()
        }

        // DEX 类移除子开关联动
        binding.deDexSwitch.setOnCheckedChangeListener { _, checked ->
            binding.deDexOptionsContainer.visibility = if (checked) View.VISIBLE else View.GONE
        }

        binding.startButton.onClick {
            val mainActivity = activity as? MainActivity ?: return@onClick
            if (openingReview || parentFragmentManager.isStateSaved || mainActivity.isFinishing) return@onClick
            openingReview = true
            binding.startButton.isEnabled = false
            val options = BuildOptions(
                compileLua = binding.compileSwitch.isChecked,
                deDex = binding.deDexSwitch.isChecked,
                skipSmaliComment = binding.skipSmaliCommentSwitch.isChecked,
                skipDexDebug = binding.skipDexDebugSwitch.isChecked,
                keepIcon = binding.keepIcon.isChecked,
                keepOpt = binding.keepOpt.isChecked,
                keepAService = binding.keepAservice.isChecked,
                keepWService = binding.keepWservice.isChecked,
                keepLuaService = binding.keepLuaService.isChecked,
                keepNotificationService = binding.keepNotificationService.isChecked,
                v1 = binding.chipV1.isChecked,
                v2 = binding.chipV2.isChecked,
                v3 = binding.chipV3.isChecked,
                v4 = binding.chipV4.isChecked
            )
            val basePackage = mainActivity.selectedBasePackage()
            mainActivity.setFragment(BuildExecutingFragment.newInstance(project, options, basePackage))
        }
    }

    private fun applyBottomBarInsets() {
        val scrollPadding = binding.contentScroll.paddingBottom
        val barPadding = binding.bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomBar) { bar, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            bar.updatePadding(bottom = barPadding + bars.bottom)
            binding.contentScroll.updatePadding(bottom = scrollPadding + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.bottomBar)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
