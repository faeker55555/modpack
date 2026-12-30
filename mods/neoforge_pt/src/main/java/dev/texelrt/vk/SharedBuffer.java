package dev.texelrt.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRExternalMemoryFd.vkGetMemoryFdKHR;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Device-local buffer whose memory is exported as a file descriptor (s-0537). OpenGL imports it, so the finished frame never leaves video memory:
 * no readback over PCIe, no copy on the game thread, no upload. See GlPresenter for the other end.
 */
public final class SharedBuffer implements AutoCloseable {
    private final VulkanContext ctx;
    public final long buffer, memory;
    /** Usable bytes, and the size of the whole allocation (the importer has to name the latter). */
    public final long size, allocationSize;
    private int fd;

    private SharedBuffer(VulkanContext ctx, long buffer, long memory, long size, long allocationSize, int fd) {
        this.ctx = ctx;
        this.buffer = buffer;
        this.memory = memory;
        this.size = size;
        this.allocationSize = allocationSize;
        this.fd = fd;
    }

    public static SharedBuffer create(VulkanContext c, long size) {
        if (!c.externalMemoryFd) throw new IllegalStateException("VK_KHR_external_memory_fd is not enabled");
        try (MemoryStack stack = stackPush()) {
            VkExternalMemoryBufferCreateInfo ext = VkExternalMemoryBufferCreateInfo.calloc(stack).sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT);
            VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack).sType$Default().pNext(ext.address())
                .size(size).usage(VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pb = stack.mallocLong(1);
            VkUtil.check(vkCreateBuffer(c.device, bci, null, pb), "vkCreateBuffer(shared " + size + ")");
            long buf = pb.get(0), mem = VK_NULL_HANDLE;
            try {
                VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
                vkGetBufferMemoryRequirements(c.device, buf, req);
                int type = c.findMemoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
                if (type < 0) throw new IllegalStateException("no exportable device-local memory type");
                VkExportMemoryAllocateInfo ex = VkExportMemoryAllocateInfo.calloc(stack).sType$Default()
                    .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT);
                VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack).sType$Default().pNext(ex.address())
                    .allocationSize(req.size()).memoryTypeIndex(type);
                LongBuffer pm = stack.mallocLong(1);
                VkUtil.check(vkAllocateMemory(c.device, mai, null, pm), "vkAllocateMemory(shared)");
                mem = pm.get(0);
                VkUtil.check(vkBindBufferMemory(c.device, buf, mem, 0), "vkBindBufferMemory(shared)");
                VkMemoryGetFdInfoKHR gi = VkMemoryGetFdInfoKHR.calloc(stack).sType$Default().memory(mem)
                    .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT);
                IntBuffer pf = stack.mallocInt(1);
                VkUtil.check(vkGetMemoryFdKHR(c.device, gi, pf), "vkGetMemoryFdKHR");
                return new SharedBuffer(c, buf, mem, size, req.size(), pf.get(0));
            } catch (RuntimeException e) {
                vkDestroyBuffer(c.device, buf, null);
                if (mem != VK_NULL_HANDLE) vkFreeMemory(c.device, mem, null);
                throw e;
            }
        }
    }

    /** The file descriptor, once: a successful GL import takes ownership of it. */
    public int takeFd() {
        int f = fd;
        fd = -1;
        return f;
    }

    @Override
    public void close() {
        vkDestroyBuffer(ctx.device, buffer, null);
        vkFreeMemory(ctx.device, memory, null);      // the importer holds its own reference to the memory
    }
}
