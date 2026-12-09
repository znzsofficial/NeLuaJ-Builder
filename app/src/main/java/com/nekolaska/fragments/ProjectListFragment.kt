package com.nekolaska.fragments

import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentProjectListBinding
import com.nekolaska.MainActivity
import com.nekolaska.adapter.ProjectListAdapter
import com.nekolaska.adapter.ProjectListEntry
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.InitConfigException
import com.nekolaska.data.ProjectItem
import com.nekolaska.ktx.view.applyNavigationBarPadding
import com.nekolaska.ktx.view.fastScroller
import com.nekolaska.ktx.view.linearLayoutManager
import com.nekolaska.ktx.view.onClick
import com.nekolaska.ktx.view.revealLoadedPanel
import com.nekolaska.widget.SkeletonShape
import com.nekolaska.widget.configureSkeleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

class ProjectListFragment : ProviderFragment() {
    private val projectDirectory = Environment.getExternalStorageDirectory().resolve("LuaJ/Projects")
    private var _binding: FragmentProjectListBinding? = null
    private val binding get() = _binding!!
    private var refreshJob: Job? = null
    private var lastProjects: List<ProjectListEntry>? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentProjectListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.applyNavigationBarPadding(binding.recyclerView, binding.listStatusScroll, binding.listLoading.root)
        binding.listLoading.configureSkeleton(SkeletonShape.PROJECTS, R.string.workflow_projects_loading)
        binding.listPath.text = projectDirectory.absolutePath
        binding.listRetry.onClick { refreshList() }
        val projectsAdapter = ProjectListAdapter { project ->
            activity<MainActivity> { setFragment(ProjectDetailFragment.newInstance(project)) }
        }
        binding.recyclerView.apply {
            linearLayoutManager()
            adapter = projectsAdapter
            fastScroller().setPadding(0, 16, 4, 16).build()
        }
        lastProjects?.let { renderProjects(projectsAdapter, it) }
    }

    override fun onResume() {
        super.onResume()
        activity?.setTitle(R.string.title_projects)
        refreshList()
    }

    private fun refreshList() {
        refreshJob?.cancel()
        val adapter = binding.recyclerView.adapter as ProjectListAdapter
        val loading = binding.listLoading.root
        loading.clear()
        if (!binding.recyclerView.isVisible && !binding.listStatusScroll.isVisible) loading.showIfSlow()
        binding.listRetry.isEnabled = false
        refreshJob = viewLifecycleOwner.lifecycleScope.launch {
            val projects = try {
                withContext(Dispatchers.IO) { scanProjects() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                loading.clear()
                lastProjects = null
                adapter.submitList(null)
                showStatus(R.string.workflow_projects_read_failed, R.string.workflow_projects_read_failed_hint)
                return@launch
            }
            val replacedPlaceholder = loading.isVisible
            loading.clear()
            binding.listRetry.isEnabled = true
            if (projects != lastProjects) {
                lastProjects = projects
                renderProjects(adapter, projects)
                if (replacedPlaceholder) binding.recyclerView.revealLoadedPanel()
            }
        }
    }

    private fun renderProjects(adapter: ProjectListAdapter, projects: List<ProjectListEntry>) {
        adapter.submitList(projects.takeIf { it.isNotEmpty() })
        if (projects.isEmpty()) {
            showStatus(R.string.workflow_projects_empty, R.string.workflow_projects_empty_hint)
        } else {
            binding.listStatusScroll.isVisible = false
            binding.recyclerView.isVisible = true
        }
    }

    private fun showStatus(title: Int, hint: Int) = with(binding) {
        recyclerView.isVisible = false
        listStatus.setText(title)
        listHint.setText(hint)
        listHint.isVisible = true
        listRetry.isEnabled = true
        listRetry.isVisible = true
        listStatusScroll.isVisible = true
    }

    private suspend fun scanProjects(): List<ProjectListEntry> {
        val root = projectDirectory.toPath()
        val scan = currentCoroutineContext()
        if (Files.notExists(root)) Files.createDirectories(root)
        return Files.newDirectoryStream(root).use { entries ->
            entries.mapNotNull { path ->
                scan.ensureActive()
                inspectProject(path.toFile())
            }
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { entry: ProjectListEntry ->
            entry.project.file.name
        }.thenBy { it.project.file.name })
    }

    private fun inspectProject(directory: File): ProjectListEntry? {
        val attributes = directory.toPath().attributesOrNull() ?: return null
        if (!attributes.isDirectory) return null

        val iconPath = directory.resolve("icon.png").takeIf(File::isFile)?.absolutePath
        fun entry(packageName: String = "", issue: Int = 0) =
            ProjectListEntry(ProjectItem(directory, iconPath, packageName), issue)

        return try {
            val initFile = directory.resolve("init.lua")
            val configAttributes = initFile.toPath().attributesOrNull(LinkOption.NOFOLLOW_LINKS)
                ?: return entry(issue = R.string.workflow_project_missing_config)
            if (!configAttributes.isRegularFile) return entry(issue = R.string.workflow_project_invalid_config_file)
            val document = InitConfigContract.read(InitConfigContract.readSource(initFile), directory.name)
            val issue = when {
                document.values.packageName.isBlank() -> R.string.workflow_project_missing_package
                document.validationErrors().isNotEmpty() -> R.string.workflow_project_invalid_config
                else -> 0
            }
            entry(document.values.packageName, issue)
        } catch (_: InitConfigException) {
            entry(issue = R.string.workflow_project_invalid_config)
        } catch (_: IOException) {
            entry(issue = R.string.workflow_project_config_read_failed)
        } catch (_: SecurityException) {
            entry(issue = R.string.workflow_project_config_read_failed)
        }
    }

    private fun Path.attributesOrNull(vararg options: LinkOption): BasicFileAttributes? = try {
        Files.readAttributes(this, BasicFileAttributes::class.java, *options)
    } catch (_: NoSuchFileException) {
        null
    }

    override fun onStop() {
        refreshJob?.cancel()
        refreshJob = null
        _binding?.listLoading?.root?.clear()
        super.onStop()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
