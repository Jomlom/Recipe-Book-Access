package com.jomlom.recipebookaccess.util;

import com.jomlom.recipebookaccess.api.RecipeBookInventoryProvider;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.StackedContents;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

public class RecipeBookAccessUtils {

    private static final Map<Slot, List<SlotOriginPortion>> originMap = new HashMap<>();
    private static final Map<Player, Map<GridKey, List<SlotOriginPortion>>> rememberedOrigins = new WeakHashMap<>();

    public static List<Slot> gridSlots(AbstractContainerMenu menu) {
        if (menu instanceof AbstractFurnaceMenu) {
            return List.of(menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT));
        }
        return menu.slots.stream().filter(slot -> slot.container instanceof CraftingContainer).toList();
    }

    public static void populateCustomRecipeFinder(StackedContents recipeFinder, RecipeBookInventoryProvider customPopulator) {
        for (Container inventory : customPopulator.getInventoriesForAutofill()) {
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                recipeFinder.accountStack(inventory.getItem(i));
            }
        }
    }

    public static void populateCustomRecipeFinder(StackedContents recipeFinder, List<ItemStack> items) {
        recipeFinder.clear();
        for (ItemStack itemStack : items) {
            recipeFinder.accountStack(itemStack);
        }
    }

    public static void populateCustomRecipeFinderFromInventories(StackedContents recipeFinder, List<Container> inventories) {
        for (Container inventory : inventories) {
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                recipeFinder.accountStack(inventory.getItem(i));
            }
        }
    }

    // appends each source's portion instead of overwriting so multi-source slots are remembered
    public static int customFillInputSlot(Slot slot, ItemStack stack, int count, RecipeBookInventoryProvider customPop) {
        return customFillInputSlot(slot, stack, count, customPop.getInventoriesForAutofill());
    }

    public static int customFillInputSlot(Slot slot, ItemStack stack, int count, List<Container> inventories) {
        ItemStack slotStack = slot.getItem();

        for (Container inv : inventories) {
            int matchingIndex = getMatchingSlotForInventory(inv, stack, slotStack);
            if (matchingIndex != -1) {
                ItemStack invStack = inv.getItem(matchingIndex);
                ItemStack removedStack;
                if (count < invStack.getCount()) {
                    removedStack = inv.removeItem(matchingIndex, count);
                } else {
                    removedStack = inv.removeItemNoUpdate(matchingIndex);
                }

                int removedCount = removedStack.getCount();
                if (removedCount > 0) {
                    originMap.computeIfAbsent(slot, unused -> new ArrayList<>())
                            .add(new SlotOriginPortion(inv, matchingIndex, removedCount, removedStack.copyWithCount(1)));
                }

                if (slotStack.isEmpty()) {
                    slot.set(removedStack);
                } else {
                    slotStack.grow(removedCount);
                }
                return count - removedCount;
            }
        }
        return -1;
    }

    private static int getMatchingSlotForInventory(Container inv, ItemStack item, ItemStack stack) {
        for (int i = 0; i < inv.getContainerSize(); ++i) {
            ItemStack currentStack = inv.getItem(i);
            if (!currentStack.isEmpty()
                    && currentStack.is(item.getItemHolder())
                    && usableWhenFillingSlot(stack)
                    && (stack.isEmpty() || ItemStack.isSameItemSameComponents(stack, currentStack))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean usableWhenFillingSlot(ItemStack stack) {
        return !stack.isDamaged() && !stack.isEnchanted() && !stack.has(DataComponents.CUSTOM_NAME);
    }

    // keeps where persistent grids got their items so reopening the menu can still return them
    public static void rememberOrigins(Player player, AbstractContainerMenu menu, List<Slot> gridSlots) {
        Map<GridKey, List<SlotOriginPortion>> remembered = rememberedOrigins.computeIfAbsent(player, unused -> new HashMap<>());
        for (Slot slot : gridSlots) {
            GridKey key = new GridKey(menu.getClass(), slot.index);
            List<SlotOriginPortion> portions = new ArrayList<>(remembered.getOrDefault(key, List.of()));
            portions.addAll(originMap.getOrDefault(slot, List.of()));

            ItemStack held = slot.getItem();
            int room = held.getCount();
            List<SlotOriginPortion> kept = new ArrayList<>();
            for (int i = portions.size() - 1; i >= 0 && room > 0; i--) {
                SlotOriginPortion portion = portions.get(i);
                if (portion.container() instanceof Inventory || !ItemStack.isSameItem(portion.item(), held)) continue;
                kept.add(0, portion);
                room -= portion.count();
            }
            if (kept.isEmpty()) {
                remembered.remove(key);
            } else {
                remembered.put(key, kept);
            }
        }
        originMap.keySet().removeAll(gridSlots);
    }

    // returns each portion to its exact origin slot first then falls back to the origin container
    public static boolean tryReturnItemToOrigin(Slot slot, ItemStack stack, Player player) {
        List<SlotOriginPortion> portions = originMap.remove(slot);
        if (portions == null) {
            Map<GridKey, List<SlotOriginPortion>> remembered = rememberedOrigins.get(player);
            portions = remembered == null ? null : remembered.remove(new GridKey(player.containerMenu.getClass(), slot.index));
        }
        if (portions == null) {
            return false;
        }

        for (SlotOriginPortion portion : portions) {
            if (stack.isEmpty()) break;
            if (!ItemStack.isSameItem(portion.item(), stack)) continue;
            if (portion.container() instanceof BlockEntity block && block.isRemoved()) continue;

            ItemStack piece = stack.split(Math.min(portion.count(), stack.getCount()));
            returnToExactSlot(portion, piece);
            if (!piece.isEmpty()) {
                insertStackIntoInventory(portion.container(), piece);
            }
            if (!piece.isEmpty()) {
                stack.grow(piece.getCount());
            }
        }

        return stack.isEmpty();
    }

    private static void returnToExactSlot(SlotOriginPortion origin, ItemStack stack) {
        ItemStack exact = origin.container().getItem(origin.slotIndex());
        if (!exact.isEmpty() && !ItemStack.isSameItemSameComponents(exact, stack)) {
            return;
        }

        int maxStackSize = Math.min(stack.getMaxStackSize(), exact.isEmpty() ? stack.getMaxStackSize() : exact.getMaxStackSize());
        int availableSpace = maxStackSize - exact.getCount();
        if (availableSpace <= 0) return;

        stack.shrink(store(origin.container(), origin.slotIndex(), stack, Math.min(availableSpace, stack.getCount())));
    }

    private record GridKey(Class<?> menu, int slot) {}

    private record SlotOriginPortion(Container container, int slotIndex, int count, ItemStack item) {}

    private static boolean insertStackIntoInventory(Container inv, ItemStack stack) {
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack invStack = inv.getItem(i);
            if (!invStack.isEmpty() && ItemStack.isSameItemSameComponents(invStack, stack) && inv.canPlaceItem(i, stack)) {
                int maxStackSize = Math.min(invStack.getMaxStackSize(), stack.getMaxStackSize());
                int availableSpace = maxStackSize - invStack.getCount();
                if (availableSpace > 0) {
                    stack.shrink(store(inv, i, stack, Math.min(availableSpace, stack.getCount())));
                    if (stack.isEmpty()) {
                        return true;
                    }
                }
            }
        }
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).isEmpty() && inv.canPlaceItem(i, stack)) {
                stack.shrink(store(inv, i, stack, stack.getCount()));
                if (stack.isEmpty()) {
                    return true;
                }
            }
        }
        return stack.isEmpty();
    }

    private static int store(Container container, int slot, ItemStack stack, int amount) {
        int before = container.getItem(slot).getCount();
        container.setItem(slot, stack.copyWithCount(before + amount));
        ItemStack after = container.getItem(slot);
        if (after.isEmpty() || !ItemStack.isSameItemSameComponents(after, stack)) return 0;
        return Math.max(0, Math.min(amount, after.getCount() - before));
    }
}
