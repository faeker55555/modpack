package dev.winter.candy;

import java.util.List;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.gui.builder.IRecipeLayoutBuilder;
import mezz.jei.api.gui.drawable.IDrawable;
import mezz.jei.api.gui.widgets.IRecipeExtrasBuilder;
import mezz.jei.api.gui.placement.HorizontalAlignment;
import mezz.jei.api.recipe.IFocusGroup;
import mezz.jei.api.recipe.RecipeType;
import mezz.jei.api.recipe.category.IRecipeCategory;
import mezz.jei.api.registration.IRecipeCatalystRegistration;
import mezz.jei.api.registration.IRecipeCategoryRegistration;
import mezz.jei.api.registration.IRecipeRegistration;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

// This class is discovered only by JEI. No common entry point references JEI classes.
@JeiPlugin
public final class CandyJei implements IModPlugin {
    private enum Pulling { CANE }
    private static final RecipeType<Pulling> TYPE = RecipeType.create(Candy.MOD, "pulling", Pulling.class);

    @Override public ResourceLocation getPluginUid() { return Candy.id("jei"); }

    @Override public void registerCategories(IRecipeCategoryRegistration registration) {
        var gui = registration.getJeiHelpers().getGuiHelper();
        registration.addRecipeCategories(new Category(gui.createDrawableItemStack(new ItemStack(Candy.PULLER.get()))));
    }

    @Override public void registerRecipes(IRecipeRegistration registration) {
        registration.addRecipes(TYPE, List.of(Pulling.CANE));
    }

    @Override public void registerRecipeCatalysts(IRecipeCatalystRegistration registration) {
        registration.addRecipeCatalysts(TYPE, Candy.PULLER.get());
    }

    private record Category(IDrawable icon) implements IRecipeCategory<Pulling> {
        @Override public RecipeType<Pulling> getRecipeType() { return TYPE; }
        @Override public Component getTitle() { return Candy.PULLER.get().getName(); }
        @Override public IDrawable getIcon() { return icon; }
        @Override public int getWidth() { return 144; }
        @Override public int getHeight() { return 53; }

        @Override public void setRecipe(IRecipeLayoutBuilder layout, Pulling recipe, IFocusGroup focus) {
            layout.addInputSlot(21, 6).setStandardSlotBackground().addItemLike(Candy.BLANK.get());
            layout.addOutputSlot(107, 6).setStandardSlotBackground().addItemLike(Candy.CANE.get());
        }

        @Override public void createRecipeExtras(IRecipeExtrasBuilder extras, Pulling recipe, IFocusGroup focus) {
            extras.addAnimatedRecipeArrowWidget(75).setPosition(60, 6);
            extras.addText(Component.translatable("jei.winter_workshop.turns"), 144, 20)
                .setTextAlignment(HorizontalAlignment.CENTER).setPosition(0, 31);
        }
    }
}
