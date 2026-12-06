package com.jomlom.recipebookaccess.util;

import com.jomlom.recipebookaccess.api.RecipeBookInventoryProvider;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.StackedItemContents;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Predicate;

public class RecipeBookAccessUtils {

    private static final Map<Slot, List<OriginPortion>> originMap = new HashMap<>();
    private static final Map<Player, Map<GridKey, List<OriginPortion>>> rememberedOrigins = new WeakHashMap<>();
    private static final Map<Object, RecipeHolder> lastPlacedRecipe = new WeakHashMap<>();

    public static boolean isDifferentRecipe(Object menu, RecipeHolder recipe) {
        RecipeHolder previous = lastPlacedRecipe.put(menu, recipe);
        return !recipe.equals(previous);
    }

    public static void populateStackedContents(StackedItemContents recipeFinder, List<ItemStack> items) {
        recipeFinder.clear();
        for (ItemStack itemStack : items) {
            recipeFinder.accountStack(itemStack);
        }
    }

    public static List<Slot> gridSlots(AbstractContainerMenu menu) {
        if (menu instanceof AbstractCraftingMenu craftingMenu) {
            return craftingMenu.getInputGridSlots();
        }
        if (menu instanceof AbstractFurnaceMenu) {
            return List.of(menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT));
        }
        return List.of();
    }

    public static SyntheticInventory buildSyntheticInventory(Player player, RecipeBookInventoryProvider customPop, RecipeHolder<?> recipe) {
        Inventory synthetic = new Inventory(player);
        List<StackOrigin> origins = new ArrayList<>();

        Predicate<ItemStack> isRelevant = relevanceFilter(recipe);
        int ingredientCount = recipe.value().placementInfo().ingredients().size();
        Map<Item, Integer> loaded = new HashMap<>();

        outer:
        for (Container inv : customPop.getInventoriesForAutofill()) {
            for (int slotIndex = 0; slotIndex < inv.getContainerSize(); slotIndex++) {
                ItemStack stack = inv.getItem(slotIndex);
                if (stack.isEmpty() || !isRelevant.test(stack)) continue;
                int count = loaded.getOrDefault(stack.getItem(), 0);
                if (count >= stack.getMaxStackSize() * ingredientCount) continue;
                if (origins.size() >= synthetic.getContainerSize()) break outer;
                loaded.put(stack.getItem(), count + stack.getCount());
                synthetic.setItem(origins.size(), stack.copy());
                origins.add(new StackOrigin(inv, slotIndex, stack.getCount()));
            }
        }

        return new SyntheticInventory(synthetic, origins);
    }

    private static Predicate<ItemStack> relevanceFilter(RecipeHolder<?> recipe) {
        List<Ingredient> ingredients = recipe.value().placementInfo().ingredients();
        return stack -> {
            for (Ingredient ingredient : ingredients) {
                if (ingredient.test(stack)) {
                    return true;
                }
            }
            return false;
        };
    }

    public static void reconcileSyntheticInventory(SyntheticInventory synthetic, RecipeBookInventoryProvider customPop) {
        Inventory inv = synthetic.inventory;
        List<StackOrigin> origins = synthetic.origins;

        for (int i = 0; i < origins.size(); i++) {
            StackOrigin origin = origins.get(i);
            ItemStack current = inv.getItem(i);

            if (current.isEmpty()) {
                origin.container.removeItem(origin.slotIndex, origin.originalCount);
                continue;
            }

            ItemStack originNow = origin.container.getItem(origin.slotIndex);
            if (!originNow.isEmpty() && !ItemStack.isSameItemSameComponents(current, originNow)) {
                continue;
            }

            int delta = current.getCount() - origin.originalCount;
            if (delta < 0) {
                origin.container.removeItem(origin.slotIndex, -delta);
            } else if (delta > 0) {
                ItemStack toAdd = current.copyWithCount(delta);
                if (!insertStackIntoInventory(origin.container, toAdd) && !toAdd.isEmpty()) {
                    depositLeftover(toAdd, customPop, inv.player);
                }
            }
        }

        for (int i = origins.size(); i < inv.getContainerSize(); i++) {
            ItemStack extra = inv.getItem(i);
            if (!extra.isEmpty()) {
                depositLeftover(extra, customPop, inv.player);
            }
        }
    }

    private static void depositLeftover(ItemStack stack, RecipeBookInventoryProvider customPop, Player fallbackPlayer) {
        for (Container inv : customPop.getInventoriesForAutofill()) {
            if (stack.isEmpty()) return;
            insertStackIntoInventory(inv, stack);
        }
        if (!stack.isEmpty()) {
            fallbackPlayer.getInventory().placeItemBackInInventory(stack, false);
        }
    }

    public static Map<Slot, Integer> snapshotGridCounts(List<Slot> gridSlots) {
        Map<Slot, Integer> counts = new HashMap<>();
        for (Slot slot : gridSlots) {
            counts.put(slot, slot.getItem().getCount());
        }
        return counts;
    }

    // attributes only newly added units per slot and appends them to any portions already recorded
    public static void trackGridSlotOrigins(List<Slot> gridSlots, SyntheticInventory synthetic, Map<Slot, Integer> beforeCounts) {
        List<StackOrigin> origins = synthetic.origins;
        Inventory inv = synthetic.inventory;

        Map<StackOrigin, Integer> remainingConsumed = new LinkedHashMap<>();
        for (int i = 0; i < origins.size(); i++) {
            StackOrigin origin = origins.get(i);
            int consumed = origin.originalCount - inv.getItem(i).getCount();
            if (consumed > 0) {
                remainingConsumed.put(origin, consumed);
            }
        }

        for (Slot slot : gridSlots) {
            ItemStack stack = slot.getItem();
            if (stack.isEmpty()) continue;

            int before = beforeCounts.getOrDefault(slot, 0);
            int newlyAdded = stack.getCount() - before;
            if (newlyAdded <= 0) continue;

            List<OriginPortion> portions = new ArrayList<>();
            int remaining = newlyAdded;

            for (Map.Entry<StackOrigin, Integer> entry : remainingConsumed.entrySet()) {
                if (remaining <= 0) break;
                if (entry.getValue() <= 0) continue;
                StackOrigin origin = entry.getKey();
                if (!ItemStack.isSameItem(stack, origin.container.getItem(origin.slotIndex))) continue;

                int take = Math.min(remaining, entry.getValue());
                portions.add(new OriginPortion(origin, take, stack.copyWithCount(1)));
                entry.setValue(entry.getValue() - take);
                remaining -= take;
            }

            if (!portions.isEmpty()) {
                originMap.computeIfAbsent(slot, unused -> new ArrayList<>()).addAll(portions);
            }
        }
    }

    public static boolean incrementPlacedRecipe(List<Slot> gridSlots, RecipeBookInventoryProvider customPop, Player player) {
        List<Slot> filled = gridSlots.stream().filter(Slot::hasItem).toList();
        if (filled.isEmpty()) return false;

        List<Take> takes = planIncrement(filled, customPop.getInventoriesForAutofill());
        if (takes != null) {
            applyTakes(takes);
            player.getInventory().setChanged();
        }
        return true;
    }

    private static List<Take> planIncrement(List<Slot> filled, List<Container> containers) {
        int targetCount = filled.stream().mapToInt(slot -> slot.getItem().getCount()).min().getAsInt() + 1;
        List<Take> takes = new ArrayList<>();

        for (Slot slot : filled) {
            ItemStack placed = slot.getItem();
            int needed = targetCount - placed.getCount();
            if (needed <= 0) continue;
            if (targetCount > placed.getMaxStackSize()) return null;

            for (Container container : containers) {
                for (int i = 0; i < container.getContainerSize() && needed > 0; i++) {
                    ItemStack stack = container.getItem(i);
                    if (stack.isEmpty() || !ItemStack.isSameItemSameComponents(placed, stack)) continue;

                    int amount = Math.min(needed, stack.getCount() - reservedFrom(takes, container, i));
                    if (amount <= 0) continue;

                    takes.add(new Take(slot, new StackOrigin(container, i, stack.getCount()), amount));
                    needed -= amount;
                }
            }
            if (needed > 0) return null;
        }
        return takes;
    }

    private static void applyTakes(List<Take> takes) {
        for (Take take : takes) {
            take.origin.container.removeItem(take.origin.slotIndex, take.count);
            ItemStack placed = take.slot.getItem();
            placed.grow(take.count);
            take.slot.set(placed);
            originMap.computeIfAbsent(take.slot, unused -> new ArrayList<>())
                    .add(new OriginPortion(take.origin, take.count, placed.copyWithCount(1)));
        }
    }

    private static int reservedFrom(List<Take> takes, Container container, int slotIndex) {
        int reserved = 0;
        for (Take take : takes) {
            if (take.origin.container == container && take.origin.slotIndex == slotIndex) {
                reserved += take.count;
            }
        }
        return reserved;
    }

    public static void returnGridSlotsToOrigins(List<Slot> gridSlots, Player player) {
        for (Slot slot : gridSlots) {
            ItemStack stack = slot.getItem().copy();
            if (stack.isEmpty()) {
                originMap.remove(slot);
                continue;
            }

            boolean returned = tryReturnItemToOrigin(slot, stack, player);
            if (!returned) {
                player.getInventory().placeItemBackInInventory(stack.copyAndClear(), false);
            }
            slot.set(stack);
        }
    }

    // keeps where persistent grids got their items so reopening the menu can still return them
    public static void rememberOrigins(Player player, AbstractContainerMenu menu, List<Slot> gridSlots) {
        Map<GridKey, List<OriginPortion>> remembered = rememberedOrigins.computeIfAbsent(player, unused -> new HashMap<>());
        for (Slot slot : gridSlots) {
            GridKey key = new GridKey(menu.getClass(), slot.index);
            List<OriginPortion> portions = new ArrayList<>(remembered.getOrDefault(key, List.of()));
            portions.addAll(originMap.getOrDefault(slot, List.of()));

            ItemStack held = slot.getItem();
            int room = held.getCount();
            List<OriginPortion> kept = new ArrayList<>();
            for (int i = portions.size() - 1; i >= 0 && room > 0; i--) {
                OriginPortion portion = portions.get(i);
                if (portion.origin.container instanceof Inventory || !ItemStack.isSameItem(portion.item, held)) continue;
                kept.add(0, portion);
                room -= portion.count;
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
        List<OriginPortion> portions = originMap.remove(slot);
        if (portions == null) {
            Map<GridKey, List<OriginPortion>> remembered = rememberedOrigins.get(player);
            portions = remembered == null ? null : remembered.remove(new GridKey(player.containerMenu.getClass(), slot.index));
        }
        if (portions == null) {
            return false;
        }

        for (OriginPortion portion : portions) {
            if (stack.isEmpty()) break;
            if (!ItemStack.isSameItem(portion.item, stack)) continue;
            if (portion.origin.container instanceof BlockEntity block && block.isRemoved()) continue;

            ItemStack piece = stack.split(Math.min(portion.count, stack.getCount()));
            returnToExactSlot(portion.origin, piece);
            if (!piece.isEmpty()) {
                insertStackIntoInventory(portion.origin.container, piece);
            }
            if (!piece.isEmpty()) {
                stack.grow(piece.getCount());
            }
        }

        return stack.isEmpty();
    }

    private static void returnToExactSlot(StackOrigin origin, ItemStack stack) {
        ItemStack exact = origin.container.getItem(origin.slotIndex);
        if (!exact.isEmpty() && !ItemStack.isSameItemSameComponents(exact, stack)) {
            return;
        }

        int maxStackSize = Math.min(stack.getMaxStackSize(), exact.isEmpty() ? stack.getMaxStackSize() : exact.getMaxStackSize());
        int availableSpace = maxStackSize - exact.getCount();
        if (availableSpace <= 0) return;

        stack.shrink(store(origin.container, origin.slotIndex, stack, Math.min(availableSpace, stack.getCount())));
    }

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

    private record GridKey(Class<?> menu, int slot) {}

    private record StackOrigin(Container container, int slotIndex, int originalCount) {}

    private record OriginPortion(StackOrigin origin, int count, ItemStack item) {}

    private record Take(Slot slot, StackOrigin origin, int count) {}

    public static final class SyntheticInventory {
        public final Inventory inventory;
        public final List<StackOrigin> origins;

        private SyntheticInventory(Inventory inventory, List<StackOrigin> origins) {
            this.inventory = inventory;
            this.origins = origins;
        }
    }
}
