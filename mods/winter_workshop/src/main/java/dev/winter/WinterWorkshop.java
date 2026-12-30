package dev.winter;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.registries.DeferredRegister;

@Mod(WinterWorkshop.ID)
public final class WinterWorkshop {
    public static final String ID = "winter_workshop";

    public WinterWorkshop(IEventBus bus) {
        Cozy.init(bus);
        dev.winter.candy.Candy.init(bus);
        dev.winter.festive.Festive.init(bus);
        var tabs = DeferredRegister.create(Registries.CREATIVE_MODE_TAB, ID);
        tabs.register("winter", () -> CreativeModeTab.builder()
            .title(Component.translatable("tab.winter_workshop"))
            .icon(() -> Cozy.GLOBE.get().asItem().getDefaultInstance())
            .displayItems((params, out) -> BuiltInRegistries.ITEM.entrySet().stream()
                .filter(e -> ID.equals(e.getKey().location().getNamespace()))
                .forEach(e -> out.accept(e.getValue())))
            .build());
        tabs.register(bus);
    }
}
