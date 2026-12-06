package com.jomlom.recipebookaccess.mixin;

import com.jomlom.recipebookaccess.api.RecipeBookInventoryProvider;
import com.jomlom.recipebookaccess.util.RecipeBookAccessUtils;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.RecipeBookMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
public abstract class ScreenHandlerMixin {

    @Inject(method = "doCloseContainer", at = @At("HEAD"))
    private void onClosedInject(CallbackInfo ci) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        AbstractContainerMenu handler = player.containerMenu;
        if (handler instanceof RecipeBookMenu<?> screenHandler && screenHandler instanceof RecipeBookInventoryProvider customPop) {
            if (!customPop.persistentInventory()) {
                for (Slot slot : screenHandler.slots.subList(
                        customPop.inputSlotsStartIndex(),
                        customPop.inputSlotsEndIndex()
                )
                ) {
                    ItemStack stack = slot.getItem().copy();
                    boolean returned = RecipeBookAccessUtils.tryReturnItemToOrigin(slot, stack, player);
                    if (!returned) {
                        player.getInventory().placeItemBackInInventory(stack.copyAndClear(), false);
                    }
                    slot.set(stack);
                }
            } else {
                RecipeBookAccessUtils.rememberOrigins(player, handler, RecipeBookAccessUtils.gridSlots(handler));
            }
        }
    }
}
