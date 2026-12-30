package dev.texelrt.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.memByteBuffer;
import static org.lwjgl.vulkan.VK12.*;

/** One VkBuffer + one dedicated VkDeviceMemory. Optionally persistently mapped. */
public final class GpuBuffer implements AutoCloseable {
    public static final int DEVICE_LOCAL = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
    public static final int HOST = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    public static final int HOST_CACHED = HOST | VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
    /** s-0534: written by the CPU, read by the GPU on every ray hit (section table, light list, frame constants, entity vertices): CPU-writable VIDEO memory
     *  (BAR), so the shaders do not fetch it over PCIe. Write-only from the CPU side (reads are uncached). Falls back to HOST. -Dtexelrt.hostVram=false = old. */
    public static final int HOST_VRAM = "false".equals(System.getProperty("texelrt.hostVram")) ? HOST : HOST | VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;

    private final VulkanContext ctx;
    public final long buffer;
    public final long memory;
    public final long size;
    public final long address;
    /** Non-null only for host-visible memory. */
    public final ByteBuffer mapped;

    private GpuBuffer(VulkanContext ctx, long buffer, long memory, long size, long address, ByteBuffer mapped) {
        this.ctx = ctx;
        this.buffer = buffer;
        this.memory = memory;
        this.size = size;
        this.address = address;
        this.mapped = mapped;
    }

    public static GpuBuffer create(VulkanContext ctx, long size, int usage, int memFlags) {
        return create(ctx, size, usage, memFlags, memFlags);
    }

    /** Tries {@code preferred} memory properties first and falls back to {@code required}. */
    public static GpuBuffer create(VulkanContext ctx, long size, int usage, int preferred, int required) {
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack).sType$Default()
                .size(size).usage(usage | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pb = stack.mallocLong(1);
            VkUtil.check(vkCreateBuffer(ctx.device, bci, null, pb), "vkCreateBuffer(" + size + ")");
            long buf = pb.get(0);

            VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(ctx.device, buf, req);
            int type = ctx.findMemoryType(req.memoryTypeBits(), preferred);
            if (type < 0) type = ctx.findMemoryType(req.memoryTypeBits(), required);
            if (type < 0) throw new IllegalStateException("no memory type for flags " + required);

            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack).sType$Default()
                .allocationSize(req.size()).memoryTypeIndex(type);
            boolean wantAddress = (usage & VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT) != 0;
            if (wantAddress) {
                VkMemoryAllocateFlagsInfo fi = VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default()
                    .flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
                mai.pNext(fi.address());
            }
            LongBuffer pm = stack.mallocLong(1);
            VkUtil.check(vkAllocateMemory(ctx.device, mai, null, pm), "vkAllocateMemory(" + req.size() + ")");
            long mem = pm.get(0);
            VkUtil.check(vkBindBufferMemory(ctx.device, buf, mem, 0), "vkBindBufferMemory");

            long addr = 0;
            if (wantAddress) {
                VkBufferDeviceAddressInfo ai = VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(buf);
                addr = vkGetBufferDeviceAddress(ctx.device, ai);
            }
            ByteBuffer mapped = null;
            if ((ctx.memoryFlags(type) & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0) {
                PointerBuffer pp = stack.mallocPointer(1);
                VkUtil.check(vkMapMemory(ctx.device, mem, 0, size, 0, pp), "vkMapMemory");
                mapped = memByteBuffer(pp.get(0), (int) size).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            }
            return new GpuBuffer(ctx, buf, mem, size, addr, mapped);
        }
    }

    @Override
    public void close() {
        if (mapped != null) vkUnmapMemory(ctx.device, memory);
        vkDestroyBuffer(ctx.device, buffer, null);
        vkFreeMemory(ctx.device, memory, null);
    }
}
