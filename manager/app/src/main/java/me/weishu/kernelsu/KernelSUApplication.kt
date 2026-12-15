package me.weishu.kernelsu

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.UserManager
import android.system.Os
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.itos.coui.material3.CouiMaterial3Style
import com.itos.coui.theme.Coui
import me.weishu.kernelsu.data.repository.SettingsRepositoryImpl
import me.weishu.kernelsu.data.security.SecurityRepository
import me.weishu.kernelsu.data.security.SecurityRepositoryImpl
import me.weishu.kernelsu.data.backup.SecretStore
import me.weishu.kernelsu.data.backup.device.KeystoreSecretStore
import me.weishu.kernelsu.ui.component.security.BiometricAuthenticator
import me.weishu.kernelsu.ui.util.LauncherIconUtils
import me.weishu.kernelsu.ui.viewmodel.SuperUserViewModel
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.util.Locale

lateinit var ksuApp: KernelSUApplication

class KernelSUApplication : Application(), ViewModelStoreOwner {

    companion object {
        fun setEnableOnBackInvokedCallback(appInfo: ApplicationInfo, enable: Boolean) {
            runCatching {
                val applicationInfoClass = ApplicationInfo::class.java
                val method = applicationInfoClass.getDeclaredMethod("setEnableOnBackInvokedCallback", Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(appInfo, enable)
            }
        }
    }

    lateinit var okhttpClient: OkHttpClient
    val securityRepository: SecurityRepository by lazy {
        SecurityRepositoryImpl(
            getSharedPreferences(SecurityRepositoryImpl.PREFS_NAME, MODE_PRIVATE),
            canAuthenticate = { BiometricAuthenticator.isSupported(this) },        )
    }
    /** Reversible secret storage (WebDAV password); distinct from the one-way credential vault. */
    val backupSecrets: SecretStore by lazy { KeystoreSecretStore(this) }
    private val appViewModelStore by lazy { ViewModelStore() }

    private fun isUserUnlocked(): Boolean =
        getSystemService(UserManager::class.java)?.isUserUnlocked == true

    override fun onCreate() {
        super.onCreate()
        Coui.initialize(defaultStyle = CouiMaterial3Style())
        ksuApp = this
        me.weishu.kernelsu.data.sui.SuiPermissionHost.attach(this)

        if (!isUserUnlocked()) {
            return
        }

        LauncherIconUtils.applySaved(this)

        // StarSU: revive/clean the auto-reinstall listener on app start
        // (it does not survive the manager being uninstalled+reinstalled).
        if (me.weishu.kernelsu.data.security.SignatureGate.isTrusted(this)) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                // Delay redeploy/root-shell work until the first frame
                // is up; right after a reinstall the root shell and
                // package manager are still settling.
                kotlinx.coroutines.delay(5000)
                runCatching {
                    me.weishu.kernelsu.data.autoreinstall.AutoReinstall.ensureRunning(this@KernelSUApplication)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val enable = SettingsRepositoryImpl().enablePredictiveBack
            HiddenApiBypass.addHiddenApiExemptions("Landroid/content/pm/ApplicationInfo;->setEnableOnBackInvokedCallback")
            setEnableOnBackInvokedCallback(applicationInfo, enable)
        }

        val superUserViewModel = ViewModelProvider(this)[SuperUserViewModel::class.java]
        superUserViewModel.loadAppList()

        val webroot = File(dataDir, "webroot")
        if (!webroot.exists()) {
            webroot.mkdir()
        }

        // Provide working env for rust's temp_dir()
        Os.setenv("TMPDIR", cacheDir.absolutePath, true)

        okhttpClient =
            OkHttpClient.Builder().cache(Cache(File(cacheDir, "okhttp"), 10 * 1024 * 1024))
                .addInterceptor { block ->
                    block.proceed(
                        block.request().newBuilder()
                            .header("User-Agent", "KernelSU/${BuildConfig.VERSION_CODE}")
                            .header("Accept-Language", Locale.getDefault().toLanguageTag()).build()
                    )
                }.build()
    }

    override val viewModelStore: ViewModelStore
        get() = appViewModelStore
}
