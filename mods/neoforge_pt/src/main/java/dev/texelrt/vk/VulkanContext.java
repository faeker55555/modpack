package dev.texelrt.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Headless Vulkan 1.2 device with VK_KHR_ray_query + VK_KHR_acceleration_structure.
 * No Minecraft types in here on purpose: the same class is driven by the in-game renderer and
 * by the standalone harness.
 */
public final class VulkanContext implements AutoCloseable {
    public static final String[] REQUIRED_DEVICE_EXTENSIONS = {
        "VK_KHR_acceleration_structure", "VK_KHR_ray_query", "VK_KHR_deferred_host_operations"
    };

    public final VkInstance instance;
    public final VkPhysicalDevice physical;
    public final VkDevice device;
    public final VkQueue queue;
    public final int queueFamily;
    public final String deviceName;
    public final long commandPool;
    /** s-0537: buffers can be shared with OpenGL (VK_KHR_external_memory_fd, see SharedBuffer); the uuid tells whether GL runs on this very GPU. */
    public boolean externalMemoryFd;
    public final byte[] deviceUuid = new byte[16];
    private final VkPhysicalDeviceMemoryProperties memProps;

    private static boolean loaded;

    private VulkanContext(VkInstance instance, VkPhysicalDevice physical, VkDevice device, VkQueue queue,
                          int queueFamily, String deviceName, long commandPool, VkPhysicalDeviceMemoryProperties memProps) {
        this.instance = instance;
        this.physical = physical;
        this.device = device;
        this.queue = queue;
        this.queueFamily = queueFamily;
        this.deviceName = deviceName;
        this.commandPool = commandPool;
        this.memProps = memProps;
    }

    public static synchronized VulkanContext create(boolean validation) {
        if (!loaded) {
            try {
                VK.create();
            } catch (IllegalStateException alreadyCreated) {
                // LWJGL's VK class initialiser may already have loaded the loader
            }
            loaded = true;
        }
        VkInstance instance = createInstance(validation);
        try (MemoryStack stack = stackPush()) {
            IntBuffer cnt = stack.mallocInt(1);
            VkUtil.check(vkEnumeratePhysicalDevices(instance, cnt, null), "enumerate devices");
            PointerBuffer devs = stack.mallocPointer(cnt.get(0));
            VkUtil.check(vkEnumeratePhysicalDevices(instance, cnt, devs), "enumerate devices");

            String wanted = System.getProperty("texelrt.gpu", System.getenv("TEXELRT_GPU"));
            VkPhysicalDevice best = null;
            int bestScore = -1;
            List<String> log = new ArrayList<>();
            for (int i = 0; i < devs.capacity(); i++) {
                VkPhysicalDevice pd = new VkPhysicalDevice(devs.get(i), instance);
                VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
                vkGetPhysicalDeviceProperties(pd, props);
                String name = props.deviceNameString();
                String why = unsuitable(pd, props);
                log.add(name + (why == null ? " [RT capable]" : " [" + why + "]"));
                if (why != null) continue;
                int score = props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU ? 100 : 10;
                if (wanted != null && name.toLowerCase().contains(wanted.toLowerCase())) score += 1000;
                if (score > bestScore) {
                    bestScore = score;
                    best = pd;
                }
            }
            if (best == null) {
                vkDestroyInstance(instance, null);
                throw new IllegalStateException("No Vulkan device with ray query + acceleration structures: " + log);
            }
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(best, props);

            // queue family with compute
            IntBuffer qn = stack.mallocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(best, qn, null);
            VkQueueFamilyProperties.Buffer qf = VkQueueFamilyProperties.calloc(qn.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(best, qn, qf);
            int family = -1;
            for (int i = 0; i < qf.capacity(); i++) {
                int f = qf.get(i).queueFlags();
                if ((f & VK_QUEUE_COMPUTE_BIT) != 0 && (f & VK_QUEUE_GRAPHICS_BIT) != 0) { family = i; break; }
            }
            if (family < 0) {
                for (int i = 0; i < qf.capacity(); i++) {
                    if ((qf.get(i).queueFlags() & VK_QUEUE_COMPUTE_BIT) != 0) { family = i; break; }
                }
            }
            if (family < 0) throw new IllegalStateException("no compute queue");

            VkPhysicalDeviceFeatures2 f2 = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            f2.features().shaderInt64(true);
            VkPhysicalDeviceVulkan12Features v12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default()
                .bufferDeviceAddress(true);
            VkPhysicalDeviceAccelerationStructureFeaturesKHR as = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack)
                .sType$Default().accelerationStructure(true);
            VkPhysicalDeviceRayQueryFeaturesKHR rq = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack)
                .sType$Default().rayQuery(true);
            f2.pNext(v12.address());
            v12.pNext(as.address());
            as.pNext(rq.address());

            boolean shareFd = !"false".equals(System.getProperty("texelrt.interop")) && hasExtension(best, "VK_KHR_external_memory_fd");
            PointerBuffer exts = stack.mallocPointer(REQUIRED_DEVICE_EXTENSIONS.length + 1);
            for (String e : REQUIRED_DEVICE_EXTENSIONS) exts.put(stack.UTF8(e));
            if (shareFd) exts.put(stack.UTF8("VK_KHR_external_memory_fd"));
            exts.flip();

            VkDeviceQueueCreateInfo.Buffer qci = VkDeviceQueueCreateInfo.calloc(1, stack);
            qci.get(0).sType$Default().queueFamilyIndex(family).pQueuePriorities(stack.floats(1.0f));
            VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(stack).sType$Default()
                .pNext(f2.address()).pQueueCreateInfos(qci).ppEnabledExtensionNames(exts);
            PointerBuffer pDev = stack.mallocPointer(1);
            VkUtil.check(vkCreateDevice(best, dci, null, pDev), "vkCreateDevice");
            VkDevice device = new VkDevice(pDev.get(0), best, dci);

            PointerBuffer pq = stack.mallocPointer(1);
            vkGetDeviceQueue(device, family, 0, pq);
            VkQueue queue = new VkQueue(pq.get(0), device);

            VkCommandPoolCreateInfo pci = VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(family);
            LongBuffer pPool = stack.mallocLong(1);
            VkUtil.check(vkCreateCommandPool(device, pci, null, pPool), "vkCreateCommandPool");

            VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.malloc();
            vkGetPhysicalDeviceMemoryProperties(best, mp);
            VulkanContext vc = new VulkanContext(instance, best, device, queue, family, props.deviceNameString(), pPool.get(0), mp);
            vc.externalMemoryFd = shareFd;
            VkPhysicalDeviceIDProperties idp = VkPhysicalDeviceIDProperties.calloc(stack).sType$Default();
            VkPhysicalDeviceProperties2 p2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(idp.address());
            vkGetPhysicalDeviceProperties2(best, p2);
            idp.deviceUUID().get(vc.deviceUuid);
            return vc;
        }
    }

    // The VkInstance constructor enumerates every device extension on LWJGL's small thread-local stack,
    // so it must run in a scope where nothing else is allocated.
    //
    // Current NVIDIA drivers expose ~280 device extensions (> 72 KB) which overflows LWJGL's default 64 KB
    // stack, and the stack size is a static final we cannot change once the game has loaded LWJGL. So the
    // instance is created on a short-lived thread whose thread-local stack we replace with a 2 MB one.
    @SuppressWarnings("unchecked")
    private static VkInstance createInstance(boolean validation) {
        VkInstance[] result = new VkInstance[1];
        Throwable[] error = new Throwable[1];
        Thread t = new Thread(() -> {
            try {
                try {
                    java.lang.reflect.Field f = MemoryStack.class.getDeclaredField("TLS");
                    f.setAccessible(true);
                    ((ThreadLocal<MemoryStack>) f.get(null)).set(MemoryStack.create(2 << 20));
                } catch (ReflectiveOperationException | RuntimeException e) {
                    // keep the default stack; works on drivers with fewer extensions
                }
                result[0] = createInstance0(validation);
            } catch (Throwable e) {
                error[0] = e;
            }
        }, "texelrt-vk-init");
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        if (error[0] instanceof OutOfMemoryError) {
            throw new IllegalStateException("LWJGL stack too small for this driver; start the JVM with -Dorg.lwjgl.system.stackSize=512", error[0]);
        }
        if (error[0] != null) throw new IllegalStateException(error[0]);
        return result[0];
    }

    private static VkInstance createInstance0(boolean validation) {
        try (MemoryStack stack = stackPush()) {
            VkApplicationInfo app = VkApplicationInfo.calloc(stack).sType$Default()
                .pApplicationName(stack.UTF8("TexelRT")).applicationVersion(1)
                .pEngineName(stack.UTF8("TexelRT")).engineVersion(1)
                .apiVersion(VK_API_VERSION_1_2);
            VkInstanceCreateInfo ici = VkInstanceCreateInfo.calloc(stack).sType$Default().pApplicationInfo(app);
            if (validation) {
                ici.ppEnabledLayerNames(stack.pointers(stack.UTF8("VK_LAYER_KHRONOS_validation")));
            }
            PointerBuffer pInst = stack.mallocPointer(1);
            VkUtil.check(vkCreateInstance(ici, null, pInst), "vkCreateInstance");
            return new VkInstance(pInst.get(0), ici);
        }
    }

    private static boolean hasExtension(VkPhysicalDevice pd, String name) {
        try (MemoryStack stack = stackPush()) {
            IntBuffer n = stack.mallocInt(1);
            vkEnumerateDeviceExtensionProperties(pd, (String) null, n, null);
            VkExtensionProperties.Buffer eb = VkExtensionProperties.calloc(n.get(0));      // heap, see unsuitable()
            try {
                vkEnumerateDeviceExtensionProperties(pd, (String) null, n, eb);
                for (int i = 0; i < n.get(0); i++) if (name.equals(eb.get(i).extensionNameString())) return true;
            } finally {
                eb.free();
            }
        }
        return false;
    }

    private static String unsuitable(VkPhysicalDevice pd, VkPhysicalDeviceProperties props) {
        try (MemoryStack stack = stackPush()) {
            return unsuitable(pd, props, stack);
        }
    }

    /** null when suitable, otherwise the reason. */
    private static String unsuitable(VkPhysicalDevice pd, VkPhysicalDeviceProperties props, MemoryStack stack) {
        if (props.apiVersion() < VK_API_VERSION_1_2) return "needs Vulkan 1.2";
        IntBuffer n = stack.mallocInt(1);
        vkEnumerateDeviceExtensionProperties(pd, (String) null, n, null);
        Set<String> have = new HashSet<>();
        VkExtensionProperties.Buffer eb = VkExtensionProperties.calloc(n.get(0)); // heap: can exceed the 64 KB LWJGL stack
        try {
            vkEnumerateDeviceExtensionProperties(pd, (String) null, n, eb);
            for (int i = 0; i < eb.capacity(); i++) have.add(eb.get(i).extensionNameString());
        } finally {
            eb.free();
        }
        for (String e : REQUIRED_DEVICE_EXTENSIONS) if (!have.contains(e)) return "missing " + e;

        VkPhysicalDeviceFeatures2 f2 = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
        VkPhysicalDeviceVulkan12Features v12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default();
        VkPhysicalDeviceAccelerationStructureFeaturesKHR as = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack).sType$Default();
        VkPhysicalDeviceRayQueryFeaturesKHR rq = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack).sType$Default();
        f2.pNext(v12.address());
        v12.pNext(as.address());
        as.pNext(rq.address());
        vkGetPhysicalDeviceFeatures2(pd, f2);
        if (!rq.rayQuery()) return "rayQuery feature off";
        if (!as.accelerationStructure()) return "accelerationStructure feature off";
        if (!v12.bufferDeviceAddress()) return "bufferDeviceAddress off";
        if (!f2.features().shaderInt64()) return "shaderInt64 off";
        return null;
    }

    public int findMemoryType(int typeBits, int required) {
        int n = memProps.memoryTypeCount();
        for (int i = 0; i < n; i++) {
            if ((typeBits & (1 << i)) != 0 && (memProps.memoryTypes(i).propertyFlags() & required) == required) return i;
        }
        return -1;
    }

    public int memoryFlags(int typeIndex) {
        return memProps.memoryTypes(typeIndex).propertyFlags();
    }

    @Override
    public void close() {
        vkDeviceWaitIdle(device);
        vkDestroyCommandPool(device, commandPool, null);
        vkDestroyDevice(device, null);
        vkDestroyInstance(instance, null);
        memProps.free();
    }
}
