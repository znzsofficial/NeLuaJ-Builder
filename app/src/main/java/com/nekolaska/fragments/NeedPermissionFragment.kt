package com.nekolaska.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentPermissionBinding
import com.nekolaska.MainActivity
import com.nekolaska.base.ProviderFragment
import com.nekolaska.ktx.view.applyFixedFooterInsets
import com.nekolaska.ktx.view.onClick


class NeedPermissionFragment : ProviderFragment() {
    private var _binding: FragmentPermissionBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPermissionBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        activity?.setTitle(R.string.title_storage_access)
        activity<MainActivity> { refreshStorageState(this) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.applyFixedFooterInsets(binding.contentScroll, binding.actionsLayout)
        binding.grantButton.onClick {
            activity<MainActivity> { requestForStoragePermissions() }
        }
        binding.backButton.onClick { requireActivity().onBackPressedDispatcher.onBackPressed() }
        activity<MainActivity> { refreshStorageState(this) }
    }

    internal fun refreshStorageState(host: MainActivity) {
        val views = _binding ?: return
        val project = host.storageHandoffName
        views.storageHandoff.text = if (project == null) getString(R.string.workflow_storage_projects)
            else getString(R.string.workflow_storage_handoff, project)
        views.backButton.setText(if (project == null) R.string.workflow_back else R.string.workflow_back_to_ide)
        views.grantButton.setText(host.storageAction)
        views.grantButton.isEnabled = !host.requestingStorage
        views.storageFeedback.isVisible = host.storageFeedback != 0
        if (host.storageFeedback != 0) {
            views.storageFeedback.setText(host.storageFeedback)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

}
