package dev.winter.candy;

import com.simibubi.create.foundation.ponder.CreateSceneBuilder;
import net.createmod.catnip.math.Pointing;
import net.createmod.ponder.api.registration.PonderPlugin;
import net.createmod.ponder.api.registration.PonderSceneRegistrationHelper;
import net.createmod.ponder.api.scene.SceneBuilder;
import net.createmod.ponder.api.scene.SceneBuildingUtil;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

final class CandyPonder implements PonderPlugin {
    static final String[] STEPS = {
        "Pulling striped candy canes",
        "Press a mold full of caramel syrup, then apply sweet berries to the caramel with a Deployer.",
        "Insert one blank by hand or feed it through a Funnel.",
        "Turn the shaft four revolutions in either direction. A Hand Crank is enough.",
        "The hooks stop as soon as the shaft stops. Continue turning to shape the cane.",
        "Collect the cane with an empty hand or a second Funnel.",
        "Eat the cane or hang it under leaves."
    };

    public String getModId() { return Candy.MOD; }

    public void registerScenes(PonderSceneRegistrationHelper<ResourceLocation> helper) {
        helper.forComponents(Candy.PULLER.getId(), Candy.BLANK.getId(), Candy.CANE.getId())
            .addStoryBoard("candy_puller", CandyPonder::pull);
    }

    private static void pull(SceneBuilder builder, SceneBuildingUtil util) {
        CreateSceneBuilder scene = new CreateSceneBuilder(builder);
        scene.title("candy_puller", STEPS[0]);
        scene.configureBasePlate(0, 0, 5);
        var machine = util.grid().at(2, 1, 2);
        var crank = machine.west();
        var top = util.vector().topOf(machine);
        var both = util.select().fromTo(crank, machine);
        scene.world().showSection(util.select().layer(0), Direction.UP);
        scene.idle(5);
        scene.world().showSection(both, Direction.DOWN);
        scene.idle(15);
        scene.overlay().showText(90).text(STEPS[1]).placeNearTarget().pointAt(top);
        scene.idle(95);
        scene.overlay().showControls(top, Pointing.DOWN, 35).rightClick().withItem(Candy.BLANK.get().getDefaultInstance());
        scene.idle(15);
        scene.world().modifyBlockEntityNBT(util.select().position(machine), Puller.class, nbt -> {
            CompoundTag piece = new CompoundTag();
            piece.putString("id", Candy.BLANK.getId().toString());
            piece.putInt("count", 1);
            nbt.put("Piece", piece);
        });
        scene.idle(22);
        scene.overlay().showText(60).text(STEPS[2]).placeNearTarget().pointAt(top);
        scene.idle(70);
        scene.overlay().showControls(util.vector().centerOf(crank), Pointing.DOWN, 30).rightClick();
        scene.world().setKineticSpeed(both, 32);
        scene.idle(30);
        scene.overlay().showText(70).text(STEPS[3]).attachKeyFrame().placeNearTarget().pointAt(util.vector().centerOf(crank));
        scene.idle(60);
        scene.world().setKineticSpeed(both, 0);
        scene.idle(20);
        scene.overlay().showText(80).text(STEPS[4]).placeNearTarget().pointAt(top);
        scene.idle(35);
        scene.world().setKineticSpeed(both, -32);
        scene.idle(61);
        scene.world().setKineticSpeed(both, 0);
        scene.effects().indicateSuccess(machine);
        scene.idle(15);
        scene.overlay().showText(65).text(STEPS[5]).placeNearTarget().pointAt(top);
        scene.idle(70);
        scene.overlay().showControls(top, Pointing.DOWN, 30).rightClick();
        scene.idle(10);
        scene.world().modifyBlockEntityNBT(util.select().position(machine), Puller.class, tag -> {
            tag.remove("Piece");
            tag.putFloat("PullWork", 0);
        });
        scene.idle(22);
        scene.world().showSection(util.select().position(3, 2, 1), Direction.UP);
        scene.idle(10);
        scene.overlay().showControls(util.vector().of(3.5, 2, 1.5), Pointing.RIGHT, 30)
            .rightClick().withItem(new ItemStack(Candy.CANE.get()));
        scene.idle(12);
        scene.world().showSection(util.select().position(3, 1, 1), Direction.DOWN);
        scene.idle(24);
        scene.overlay().showText(60).text(STEPS[6]).placeNearTarget().pointAt(util.vector().of(3.5, 1.5, 1.5));
        scene.idle(65);
        scene.markAsFinished();
    }
}
