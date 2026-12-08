package com.nekolaska

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentTransaction
import androidx.lifecycle.lifecycleScope
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.ActivityMainBinding
import com.nekolaska.Builder.databinding.DialogSetBaseBinding
import com.nekolaska.apk.BuildWorkspace
import com.nekolaska.apk.MissingSigningKeyException
import com.nekolaska.apk.MySigner
import com.nekolaska.apk.SigningIdentityChangedException
import com.nekolaska.apk.SigningSettings
import com.nekolaska.dialog.SignConfigDialog
import com.nekolaska.fragments.NeedPermissionFragment
import com.nekolaska.fragments.ProjectListFragment
import com.nekolaska.fragments.ProjectDetailFragment
import com.nekolaska.data.ProjectItem
import com.nekolaska.ktx.io.getChild
import com.nekolaska.ktx.context.alertDialog
import com.nekolaska.ktx.context.checkSelfPermissionGranted
import com.nekolaska.ktx.context.requestPermissionsCompat
import com.nekolaska.ktx.dialog.positiveButton
import com.nekolaska.ktx.fragment.transaction
import com.nekolaska.ktx.result.launch
import com.nekolaska.utils.PermissionHelper
import com.nekolaska.utils.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class MainActivity : AppCompatActivity() {
    companion object {
        const val STORAGE_PERMISSION_CODE: Int = 23
        const val ACTION_OPEN_PROJECT = "com.nekolaska.Builder.action.OPEN_PROJECT"
        const val EXTRA_PROJECT_PATH = "com.nekolaska.Builder.extra.PROJECT_PATH"
        private const val STATE_PENDING_PROJECT = "pending_project_path"
        private const val STATE_PENDING_SIGNING_EXPORT = "pending_signing_export"
        private const val STATE_STORAGE_FEEDBACK = "storage_feedback"
        private const val STATE_STORAGE_REQUESTING = "storage_requesting"
        private const val STATE_STORAGE_APP_SETTINGS = "storage_app_settings"
    }

    private lateinit var binding: ActivityMainBinding
    private var pendingProjectPath: String? = null
    private var projectOpenInProgress = false
    private var pendingSigningExportHash: String? = null
    internal val storageHandoffName: String? get() = pendingProjectPath?.let { File(it).name }
    internal var storageFeedback: Int = 0
        private set
    internal var requestingStorage = false
        private set
    private var storageNeedsAppSettings = false
    internal val storageAction: Int
        get() = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> R.string.workflow_storage_open_files_settings
            storageNeedsAppSettings -> R.string.workflow_storage_open_app_settings
            else -> R.string.workflow_storage_allow
        }

    private val currentFragment get() = supportFragmentManager.findFragmentById(R.id.fragment_container)
    private val storageActivityResultLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            completeStorageRequest()
        }
    private val exportSigningKeyLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val expectedHash = pendingSigningExportHash
        pendingSigningExportHash = null
        if (uri == null) return@registerForActivityResult
        if (expectedHash == null) {
            Toaster.instance.show(getString(R.string.sign_export_failed))
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    MySigner(this@MainActivity).exportKey(expectedHash) {
                        contentResolver.openOutputStream(uri, "rwt")
                            ?: throw IOException("Cannot open the selected document")
                    }
                    R.string.sign_export_success
                } catch (_: SigningIdentityChangedException) {
                    R.string.sign_export_key_changed
                } catch (_: Exception) {
                    R.string.sign_export_failed
                }
            }
            Toaster.instance.show(getString(result))
        }
    }
    private val importSigningKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) SignConfigDialog(this, ::exportSigningKey).showImport(uri)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION_CODE) {
            storageNeedsAppSettings = permissions.indices.any { index ->
                grantResults.getOrNull(index) == PackageManager.PERMISSION_DENIED &&
                    !shouldShowRequestPermissionRationale(permissions[index])
            }
            completeStorageRequest()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater).apply {
            setContentView(root)
            setSupportActionBar(toolbar)
        }
        PermissionHelper.init(this)
        pendingProjectPath = savedInstanceState?.getString(STATE_PENDING_PROJECT)
        pendingSigningExportHash = savedInstanceState?.getString(STATE_PENDING_SIGNING_EXPORT)
        storageFeedback = savedInstanceState?.getInt(STATE_STORAGE_FEEDBACK) ?: 0
        requestingStorage = savedInstanceState?.getBoolean(STATE_STORAGE_REQUESTING) ?: false
        storageNeedsAppSettings = savedInstanceState?.getBoolean(STATE_STORAGE_APP_SETTINGS) ?: false
        onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (supportFragmentManager.backStackEntryCount > 0) {
                    supportFragmentManager.popBackStack()
                } else {
                    finish()
                }
            }
        })
        if (savedInstanceState == null) {
            initFragment(if (havePermission()) ProjectListFragment() else NeedPermissionFragment())
            handleProjectIntent(intent)
        }
        supportFragmentManager.addOnBackStackChangedListener(::updateNavigation)
        updateNavigation()
    }

    private fun initFragment(fragment: Fragment) {
        if (isFinishing || supportFragmentManager.isStateSaved) return
        supportFragmentManager.beginTransaction().apply {
            replace(R.id.fragment_container, fragment)
        }.commitNow()
    }

    fun setFragment(fragment: Fragment) {
        if (isFinishing || supportFragmentManager.isStateSaved) return
        supportFragmentManager.transaction {
            replace(R.id.fragment_container, fragment)
            setTransition(FragmentTransaction.TRANSIT_FRAGMENT_OPEN)
            addToBackStack(null)
        }
    }

    fun havePermission() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermissionGranted(
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) && checkSelfPermissionGranted(
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
        }

    fun requestForStoragePermissions() {
        if (requestingStorage) return
        if (havePermission()) {
            continueAfterStorageAccess()
            return
        }
        requestingStorage = true
        storageFeedback = 0
        updateStorageScreen()
        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    runCatching {
                        storageActivityResultLauncher.launch {
                            action = Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                            data = Uri.fromParts("package", packageName, null)
                        }
                    }.getOrElse {
                        storageActivityResultLauncher.launch {
                            action = Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                        }
                    }
                }
                storageNeedsAppSettings -> storageActivityResultLauncher.launch {
                    action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                    data = Uri.fromParts("package", packageName, null)
                }
                else -> requestPermissionsCompat(
                    STORAGE_PERMISSION_CODE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                )
            }
        }.onFailure {
            requestingStorage = false
            storageFeedback = R.string.workflow_storage_launch_failed
            updateStorageScreen()
        }
    }

    private fun completeStorageRequest() {
        requestingStorage = false
        if (havePermission()) {
            storageFeedback = 0
            continueAfterStorageAccess()
        } else {
            storageFeedback = R.string.workflow_storage_not_granted
            updateStorageScreen()
        }
    }

    private fun continueAfterStorageAccess() {
        if (!canOpenProject()) return
        if (currentFragment is NeedPermissionFragment) {
            initFragment(ProjectListFragment())
            updateNavigation()
        }
        openPendingProject()
    }

    private fun updateStorageScreen() {
        (currentFragment as? NeedPermissionFragment)?.refreshStorageState(this)
    }

    private fun updateNavigation() {
        supportActionBar?.setDisplayHomeAsUpEnabled(supportFragmentManager.backStackEntryCount > 0)
        invalidateOptionsMenu()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (supportFragmentManager.backStackEntryCount == 0) return super.onSupportNavigateUp()
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val showActions = currentFragment !is NeedPermissionFragment
        for (index in 0 until menu.size()) menu.getItem(index).isVisible = showActions
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_clear -> {
                alertDialog(getString(R.string.ask_clear_cache)) {
                    positiveButton(android.R.string.ok) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val cleared = BuildWorkspace.clearCaches(this@MainActivity)
                            if (cleared) withContext(Dispatchers.Main) {
                                Toaster.instance.show(getString(R.string.clear_success))
                            }
                        }
                    }
                    setNegativeButton(android.R.string.cancel, null)
                }
            }
            R.id.action_set_base -> openBaseSettings()
            R.id.action_sign_config -> openSigningManager()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    fun openBaseSettings() {
        alertDialog(getString(R.string.ask_modify_base)) {
            val dialogBinding = DialogSetBaseBinding.inflate(layoutInflater)
            val preference = getSharedPreferences("config", MODE_PRIVATE)
            setView(dialogBinding.root)
            positiveButton(android.R.string.ok) {
                val baseApkPackage = dialogBinding.etDialogSetBase.text.toString()
                preference.edit {
                    if (baseApkPackage.isEmpty()) {
                        remove("baseApkPackage")
                    } else {
                        putString("baseApkPackage", baseApkPackage)
                    }
                }
            }
            setNegativeButton(android.R.string.cancel, null)
            dialogBinding.etDialogSetBase.setText(
                preference.getString("baseApkPackage", "github.znzsofficial.neluaj")
            )
        }
    }

    fun openSigningManager() {
        SignConfigDialog(this, ::exportSigningKey, ::openSigningImportPicker).show()
    }

    private fun openSigningImportPicker() {
        runCatching { importSigningKeyLauncher.launch(arrayOf("*/*")) }.onFailure {
            Toaster.instance.show(getString(R.string.sign_import_picker_failed))
        }
    }

    private fun exportSigningKey(expected: SigningSettings? = null) {
        lifecycleScope.launch {
            val hash = try {
                withContext(Dispatchers.IO) { MySigner(this@MainActivity).prepareExport(expected) }
            } catch (_: SigningIdentityChangedException) {
                Toaster.instance.show(getString(R.string.sign_export_key_changed))
                return@launch
            } catch (_: MissingSigningKeyException) {
                Toaster.instance.show(getString(R.string.sign_export_no_key))
                return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toaster.instance.show(getString(R.string.sign_export_failed))
                return@launch
            }
            if (pendingSigningExportHash != null) return@launch
            pendingSigningExportHash = hash
            runCatching {
                exportSigningKeyLauncher.launch(MySigner.DEFAULT_EXPORT_FILE_NAME)
            }.onFailure {
                pendingSigningExportHash = null
                Toaster.instance.show(getString(R.string.sign_export_failed))
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleProjectIntent(intent)
    }

    override fun onResumeFragments() {
        super.onResumeFragments()
        continueAfterStorageAccess()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_PENDING_PROJECT, pendingProjectPath)
        outState.putString(STATE_PENDING_SIGNING_EXPORT, pendingSigningExportHash)
        outState.putInt(STATE_STORAGE_FEEDBACK, storageFeedback)
        outState.putBoolean(STATE_STORAGE_REQUESTING, requestingStorage)
        outState.putBoolean(STATE_STORAGE_APP_SETTINGS, storageNeedsAppSettings)
        super.onSaveInstanceState(outState)
    }

    private fun openPendingProject() {
        val path = pendingProjectPath ?: return
        if (projectOpenInProgress || !canOpenProject()) return
        projectOpenInProgress = true
        lifecycleScope.launch {
            try {
                if (openProject(path) && pendingProjectPath == path) pendingProjectPath = null
            } finally {
                projectOpenInProgress = false
                // Retain the same request for onResumeFragments if fragment state was saved.
                if (pendingProjectPath != path) openPendingProject()
            }
        }
    }

    private fun canOpenProject() = !isFinishing && !isDestroyed &&
        !supportFragmentManager.isStateSaved && havePermission()

    private fun handleProjectIntent(intent: Intent) {
        if (intent.action != ACTION_OPEN_PROJECT) return
        val path = intent.getStringExtra(EXTRA_PROJECT_PATH) ?: return
        intent.action = null
        intent.removeExtra(EXTRA_PROJECT_PATH)
        pendingProjectPath = path
        updateStorageScreen()
        continueAfterStorageAccess()
    }

    private suspend fun openProject(path: String): Boolean {
        val (project, error) = withContext(Dispatchers.IO) {
            val directory = runCatching { File(path).canonicalFile }.getOrNull()
            val root = runCatching {
                Environment.getExternalStorageDirectory().resolve("LuaJ/Projects").canonicalFile
            }.getOrNull()
            when {
                directory == null || root == null || !directory.isDirectory ||
                    !directory.toPath().startsWith(root.toPath()) -> null to R.string.error_project_not_found
                !directory.resolve("init.lua").isFile -> null to R.string.error_no_init_lua
                else -> ProjectItem(directory, directory.getChild("icon.png")?.absolutePath, "") to null
            }
        }
        if (pendingProjectPath != path || !canOpenProject()) return false
        if (project != null) setFragment(ProjectDetailFragment.newInstance(project))
        else Toaster.instance.show(getString(checkNotNull(error)))
        return true
    }
}
