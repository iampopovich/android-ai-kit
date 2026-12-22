package io.github.iampopovich.aikit.local

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File

/** Captures a [DeviceProfile]: memory, SoC, ABI, storage, OpenCL driver for GPU and vendor NPU libraries. */
internal class DeviceProbe(private val context: Context) {
    fun profile(): DeviceProfile {
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val (maker, model) = if (Build.VERSION.SDK_INT >= 31) {
            Build.SOC_MANUFACTURER.takeIf { it != Build.UNKNOWN } to Build.SOC_MODEL.takeIf { it != Build.UNKNOWN }
        } else {
            null to Build.HARDWARE
        }
        return DeviceProfile(
            totalRamBytes = mem.totalMem,
            availRamBytes = mem.availMem,
            socManufacturer = maker,
            socModel = model,
            abis = Build.SUPPORTED_ABIS.toList(),
            freeStorageBytes = runCatching { StatFs(context.filesDir.path).availableBytes }.getOrDefault(0L),
            gpu = OPENCL.any { File(it).exists() },
            npu = NPU.firstOrNull { (paths, _) -> paths.any { File(it).exists() } }?.second,
            sdk = Build.VERSION.SDK_INT,
        )
    }

    private companion object {
        val OPENCL = listOf("/vendor/lib64/libOpenCL.so", "/system/vendor/lib64/libOpenCL.so", "/system/lib64/libOpenCL.so", "/vendor/lib64/libOpenCL-pixel.so")
        val NPU = listOf(
            listOf("/vendor/lib64/libneuron_runtime.so", "/vendor/lib64/libapu_mdw.so") to "MediaTek APU",
            listOf("/vendor/lib64/libQnnHtp.so", "/vendor/lib64/libcdsprpc.so") to "Qualcomm Hexagon",
            listOf("/vendor/lib64/libedgetpu_util.so", "/vendor/lib64/libedgetpu_client.google.so") to "Google Tensor TPU",
            listOf("/vendor/lib64/libeden_nn_on_system.so", "/vendor/lib64/libenn_public_api_cpp.so") to "Samsung NPU",
        )
    }
}
