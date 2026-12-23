package dev.pocketvm.runtime.avf

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

/**
 * AVF 的反射门面。
 *
 * `android.system.virtualmachine.*` 是 @SystemApi，不在公开 android.jar 里，
 * 只能按类名反射；Android 14+ 的隐藏 API 限制由 HiddenApiBypass 在
 * Application.onCreate 时放开（见 [exemptHiddenApis]）。第三方 APK 使用
 * 自定义客户机还需要 MANAGE_VIRTUAL_MACHINE 与 USE_CUSTOM_VIRTUAL_MACHINE
 * 两个开发态权限（adb pm grant，见 [AvfCapabilities.grantHint]）。
 *
 * 返回 Any 保持框架边界无类型；调用方只把句柄传回本对象。
 */
object AvfReflect {

    private const val PKG = "android.system.virtualmachine"

    /** AVF debug level：NONE=0，FULL=1；读取串口输入要求 FULL。 */
    const val DEBUG_LEVEL_FULL = 1

    /** VirtualMachineConfig.CPU_TOPOLOGY_*。 */
    const val CPU_TOPOLOGY_ONE_CPU = 0
    const val CPU_TOPOLOGY_MATCH_HOST = 1

    private const val VS_NETWORK_FEATURE = "com.android.kvm.NETWORK"

    fun exemptHiddenApis() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        runCatching {
            org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/system/virtualmachine/",
                "Landroid/system/virtualizationservice/",
            )
        }
    }

    fun managerClassPresent(): Boolean =
        runCatching { Class.forName("$PKG.VirtualMachineManager") }.isSuccess

    /** 取 VirtualMachineManager；设备没有 AVF 服务时返回 null。 */
    fun manager(context: Context): Any? = runCatching {
        val cls = Class.forName("$PKG.VirtualMachineManager")
        val m = Context::class.java.getMethod("getSystemService", Class::class.java)
        m.invoke(context.applicationContext, cls)
    }.getOrNull()

    fun capabilities(manager: Any): Int =
        runCatching { invoke(manager, "getCapabilities") as? Int ?: 0 }.getOrDefault(0)

    fun isNetworkFeatureEnabled(manager: Any): Boolean = runCatching {
        invoke(manager, "isFeatureEnabled", String::class.java to VS_NETWORK_FEATURE) as? Boolean ?: true
    }.getOrDefault(true)

    fun getOrCreate(manager: Any, name: String, config: Any): Any =
        invoke(manager, "getOrCreate", String::class.java to name, configClass() to config)
            ?: error("getOrCreate 返回 null")

    fun create(manager: Any, name: String, config: Any): Any =
        invoke(manager, "create", String::class.java to name, configClass() to config)
            ?: error("create 返回 null")

    fun delete(manager: Any, name: String) {
        runCatching { invoke(manager, "delete", String::class.java to name) }
    }

    fun setConfig(vm: Any, config: Any) {
        val m = findMethod(vm.javaClass, "setConfig", configClass()).apply { isAccessible = true }
        invokeUnwrapped(m, vm, config)
    }

    private fun configClass(): Class<*> = Class.forName("$PKG.VirtualMachineConfig")

    /**
     * 按 [AvfPlan] 构造 VirtualMachineConfig。任何反射失败或框架拒绝都会
     * 抛出（由调用方翻成中文失败状态）。
     */
    fun buildConfig(
        context: Context,
        manager: Any,
        plan: AvfPlan,
        protectedVm: Boolean = false,
    ): Any {
        if (protectedVm) {
            throw IllegalArgumentException("自定义 Linux 内核不能以保护型虚拟机启动")
        }
        // 1) 自定义内核/initrd/磁盘
        val cb = newCustomImageBuilder()
        invoke(cb, "setName", String::class.java to plan.vmName)
        invoke(cb, "setKernelPath", String::class.java to plan.kernelPath)
        plan.initrdPath?.let { invoke(cb, "setInitrdPath", String::class.java to it) }
        for (token in plan.cmdline.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            invoke(cb, "addParam", String::class.java to token)
        }
        plan.rootDiskPath?.let { addDisk(cb, it, writable = true) }
        if (plan.network) {
            if (isNetworkFeatureEnabled(manager)) {
                setNetworkSupported(cb, true)
                if (plan.headlessGpu) attachHeadlessGpu(cb)
            }
        }
        val customCfg = invoke(cb, "build") ?: error("自定义镜像配置 build() 返回 null")

        // 2) 外层 VirtualMachineConfig
        val vb = newConfigBuilder(context)
        invoke(vb, "setProtectedVm", Boolean::class.javaPrimitiveType!! to false)
        invoke(vb, "setMemoryBytes", Long::class.javaPrimitiveType!! to plan.memoryBytes)
        val topology = if (plan.cpuCores <= 1) CPU_TOPOLOGY_ONE_CPU else CPU_TOPOLOGY_MATCH_HOST
        invoke(vb, "setCpuTopology", Int::class.javaPrimitiveType!! to topology)
        invoke(vb, "setDebugLevel", Int::class.javaPrimitiveType!! to DEBUG_LEVEL_FULL)
        // hvc0（virtio-console）而不是 ttyS0（PL011 被限速到 ~14 KB/s）。
        invoke(vb, "setConsoleInputDevice", String::class.java to "hvc0")
        // false：不继承 Activity 的 fd（SurfaceFlinger sync fence 会撞 SELinux）。
        invoke(vb, "setConnectVmConsole", Boolean::class.javaPrimitiveType!! to false)
        invoke(vb, "setVmOutputCaptured", Boolean::class.javaPrimitiveType!! to true)
        runCatching {
            invoke(vb, "setVmConsoleInputSupported", Boolean::class.javaPrimitiveType!! to true)
        }
        invoke(vb, "setCustomImageConfig", customImageClass() to customCfg)
        return invoke(vb, "build") ?: error("VirtualMachineConfig.build() 返回 null")
    }

    private fun newConfigBuilder(context: Context): Any =
        Class.forName("$PKG.VirtualMachineConfig\$Builder")
            .getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }
            .newInstance(context)

    private fun newCustomImageBuilder(): Any =
        Class.forName("$PKG.VirtualMachineCustomImageConfig\$Builder")
            .getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance()

    private fun customImageClass(): Class<*> =
        Class.forName("$PKG.VirtualMachineCustomImageConfig")

    private fun addDisk(builder: Any, path: String, writable: Boolean) {
        val diskCls = Class.forName("$PKG.VirtualMachineCustomImageConfig\$Disk")
        val factory = findMethod(diskCls, if (writable) "RWDisk" else "RODisk", String::class.java)
            .apply { isAccessible = true }
        val disk = invokeUnwrapped(factory, null, path) ?: error("Disk 工厂返回 null")
        // builder 可能被混淆成非 public 实现类；用 Disk 的接口类型查方法。
        val add = findMethod(builder.javaClass, "addDisk", diskCls).apply { isAccessible = true }
        invokeUnwrapped(add, builder, disk)
    }

    private fun setNetworkSupported(builder: Any, enabled: Boolean) {
        val ok = runCatching {
            invoke(builder, "useNetwork", Boolean::class.javaPrimitiveType!! to enabled)
        }.isSuccess || runCatching {
            invoke(builder, "setNetworkSupported", Boolean::class.javaPrimitiveType!! to enabled)
        }.isSuccess
        if (!ok) throw IllegalStateException("该 AVF 版本不支持网络配置开关")
    }

    /**
     * 声明无头 2D GPU：Pixel 的 virtmgr 对没有 GPU 的 VM 会选
     * crosvm_minimal（未编入 net，带网络启动会直接退出）；声明 GPU 后走
     * 完整的 crosvm。API 不存在时静默跳过（旧版本就是完整 crosvm）。
     */
    private fun attachHeadlessGpu(builder: Any) {
        runCatching {
            val gpuBuilderCls = Class.forName("$PKG.VirtualMachineCustomImageConfig\$GpuConfig\$Builder")
            val gpuCls = Class.forName("$PKG.VirtualMachineCustomImageConfig\$GpuConfig")
            val gb = gpuBuilderCls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            invoke(gb, "setBackend", String::class.java to "2d")
            runCatching { invoke(gb, "setRendererUseSurfaceless", Boolean::class.javaPrimitiveType!! to true) }
            val gpu = invoke(gb, "build") ?: error("GpuConfig.build() 返回 null")
            invoke(builder, "setGpuConfig", gpuCls to gpu)
        }
    }

    fun newVmCallback(
        onError: (Int, String?) -> Unit,
        onStopped: (Int) -> Unit,
        onDied: (Int) -> Unit,
    ): Any {
        val cls = Class.forName("$PKG.VirtualMachineCallback")
        val handler = InvocationHandler { _, method: Method, args: Array<Any?>? ->
            when (method.name) {
                "onError" -> {
                    val code = args?.getOrNull(1) as? Int ?: 0
                    val msg = args?.getOrNull(2) as? String
                    onError(code, msg)
                }
                "onStopped" -> onStopped(args?.getOrNull(1) as? Int ?: 2)
                "onDied" -> onDied(args?.getOrNull(1) as? Int ?: 2)
                else -> Unit
            }
            null
        }
        return Proxy.newProxyInstance(cls.classLoader, arrayOf(cls), handler)
    }

    fun setCallback(vm: Any, executor: Executor, callback: Any) {
        val cbCls = Class.forName("$PKG.VirtualMachineCallback")
        val m = findMethod(vm.javaClass, "setCallback", Executor::class.java, cbCls)
            .apply { isAccessible = true }
        invokeUnwrapped(m, vm, executor, callback)
    }

    fun getStatus(vm: Any): Int =
        runCatching { invoke(vm, "getStatus") as? Int ?: -1 }.getOrDefault(-1)

    fun run(vm: Any) {
        invoke(vm, "run")
    }

    /** 请求停止；抛异常时调用方知道请求没被接受，不能假装已停。 */
    fun stop(vm: Any) {
        invoke(vm, "stop")
    }

    fun consoleOutput(vm: Any): InputStream =
        invoke(vm, "getConsoleOutput") as? InputStream
            ?: error("getConsoleOutput 返回 null/非 InputStream")

    fun consoleInput(vm: Any): OutputStream =
        invoke(vm, "getConsoleInput") as? OutputStream
            ?: error("getConsoleInput 返回 null/非 OutputStream")

    /** 通过 vsock 连客户机端口（为将来端口转发/控制通道留的接口）。 */
    fun connectVsock(vm: Any, port: Long): ParcelFileDescriptor {
        val m = findMethod(vm.javaClass, "connectVsock", Long::class.javaPrimitiveType!!)
            .apply { isAccessible = true }
        return invokeUnwrapped(m, vm, port) as? ParcelFileDescriptor
            ?: error("connectVsock($port) 返回 null")
    }

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method {
        var c: Class<*>? = cls
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, *params)
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        throw NoSuchMethodException("${cls.name}.$name")
    }

    private fun invoke(target: Any, name: String, vararg typedArgs: Pair<Class<*>, Any?>): Any? {
        val argTypes = typedArgs.map { it.first }.toTypedArray()
        val argVals = typedArgs.map { it.second }.toTypedArray()
        val m = findMethod(target.javaClass, name, *argTypes).apply { isAccessible = true }
        return invokeUnwrapped(m, target, *argVals)
    }

    private fun invokeUnwrapped(m: Method, target: Any?, vararg args: Any?): Any? {
        try {
            return m.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            val cause = e.cause
            when (cause) {
                is RuntimeException -> throw cause
                is Error -> throw cause
                else -> throw RuntimeException(cause?.message ?: "反射调用失败：${m.name}", cause)
            }
        }
    }
}