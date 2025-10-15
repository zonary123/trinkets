package dev.emi.trinkets.mixin;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimap;
import com.google.common.collect.Sets;
import dev.emi.trinkets.TrinketModifiers;
import dev.emi.trinkets.TrinketPlayerScreenHandler;
import dev.emi.trinkets.api.*;
import dev.emi.trinkets.api.TrinketEnums.DropRule;
import dev.emi.trinkets.api.event.TrinketDropCallback;
import dev.emi.trinkets.api.event.TrinketEquipCallback;
import dev.emi.trinkets.api.event.TrinketUnequipCallback;
import dev.emi.trinkets.payload.SyncInventoryPayload;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.component.EnchantmentEffectComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.attribute.AttributeContainer;
import net.minecraft.entity.attribute.EntityAttribute;
import net.minecraft.entity.attribute.EntityAttributeInstance;
import net.minecraft.entity.attribute.EntityAttributeModifier;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Pair;
import net.minecraft.world.GameRules;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin extends Entity {

  @Unique
  private final Map<String, ItemStack> lastEquippedTrinkets = new HashMap<>();

  @Unique
  private final Map<String, ItemStack> reusableContentUpdates = new HashMap<>();
  @Unique
  private final Map<String, ItemStack> reusableNewlyEquipped = new HashMap<>();
  @Unique
  private final Multimap<String, EntityAttributeModifier> reusableSlotMap = HashMultimap.create();
  @Unique
  private final Set<RegistryEntry<EntityAttribute>> reusableToRemove = Sets.newHashSet();
  @Unique
  private final Map<String, NbtCompound> reusableSyncMap = new HashMap<>();

  @Shadow
  public abstract AttributeContainer getAttributes();

  private LivingEntityMixin() {
    super(null, null);
  }

  @Inject(at = @At("HEAD"), method = "canFreeze", cancellable = true)
  private void canFreeze(CallbackInfoReturnable<Boolean> cir) {
    Optional<TrinketComponent> component = TrinketsApi.getTrinketComponent((LivingEntity) (Object) this);
    if (component.isPresent()) {
      for (Pair<SlotReference, ItemStack> equipped : component.get().getAllEquipped()) {
        if (equipped.getRight().isIn(ItemTags.FREEZE_IMMUNE_WEARABLES)) {
          cir.setReturnValue(false);
          break;
        }
      }
    }
  }

  @Inject(at = @At("TAIL"), method = "dropInventory")
  private void dropInventory(CallbackInfo info) {
    LivingEntity entity = (LivingEntity) (Object) this;
    boolean keepInventory = entity.getWorld().getGameRules().getBoolean(GameRules.KEEP_INVENTORY);

    TrinketsApi.getTrinketComponent(entity).ifPresent(trinkets -> {
      for (Pair<SlotReference, ItemStack> equipped : trinkets.getAllEquipped()) {
        SlotReference ref = equipped.getLeft();
        ItemStack stack = equipped.getRight();
        if (stack.isEmpty()) continue;

        Trinket trinket = TrinketsApi.getTrinket(stack.getItem());
        DropRule dropRule = trinket.getDropRule(stack, ref, entity);
        dropRule = TrinketDropCallback.EVENT.invoker().drop(dropRule, stack, ref, entity);

        TrinketInventory inventory = ref.inventory();

        if (dropRule == DropRule.DEFAULT) dropRule = inventory.getSlotType().getDropRule();
        if (dropRule == DropRule.DEFAULT) {
          if (keepInventory && entity instanceof PlayerEntity) dropRule = DropRule.KEEP;
          else dropRule = stackHasPreventDrop(stack) ? DropRule.DESTROY : DropRule.DROP;
        }

        if (dropRule == DropRule.DROP) dropFromEntity(stack);
        if (dropRule == DropRule.DROP || dropRule == DropRule.DESTROY) inventory.setStack(ref.index(), ItemStack.EMPTY);
      }
    });
  }

  @Unique
  private boolean stackHasPreventDrop(ItemStack stack) {
    return net.minecraft.enchantment.EnchantmentHelper.hasAnyEnchantmentsWith(stack, EnchantmentEffectComponentTypes.PREVENT_EQUIPMENT_DROP);
  }

  @Unique
  private void dropFromEntity(ItemStack stack) {
    if (((Entity) this) instanceof PlayerEntity player) {
      player.dropItem(stack, true, false);
    } else {
      dropStack(stack);
    }
  }


  @Inject(at = @At("TAIL"), method = "tick")
  private void tick(CallbackInfo info) {
    LivingEntity entity = (LivingEntity) (Object) this;
    if (entity.isRemoved()) return;

    TrinketsApi.getTrinketComponent(entity).ifPresent(trinkets -> {
      reusableNewlyEquipped.clear();
      reusableContentUpdates.clear();
      reusableSyncMap.clear();

      boolean serverSide = !entity.getWorld().isClient;

      for (Pair<SlotReference, ItemStack> equipped : trinkets.getAllEquipped()) {
        SlotReference ref = equipped.getLeft();
        ItemStack newStack = equipped.getRight();
        SlotType slotType = ref.inventory().getSlotType();
        int index = ref.index();
        String key = slotType.getGroup() + "/" + slotType.getName() + "/" + index;

        ItemStack oldStack = getOldStack(slotType, index);

        Trinket newTrinket = TrinketsApi.getTrinket(newStack.getItem());
        Trinket oldTrinket = TrinketsApi.getTrinket(oldStack.getItem());

        if (!ItemStack.areEqual(newStack, oldStack)) {
          oldTrinket.onUnequip(oldStack, ref, entity);
          TrinketUnequipCallback.EVENT.invoker().onUnequip(oldStack, ref, entity);
          newTrinket.onEquip(newStack, ref, entity);
          TrinketEquipCallback.EVENT.invoker().onEquip(newStack, ref, entity);

          if (serverSide) {
            handleModifiers(entity, trinkets, ref, oldStack, newStack, reusableSlotMap, reusableToRemove);
            reusableContentUpdates.put(key, newStack.copy());
          }
        }

        newTrinket.tick(newStack, ref, entity);
        reusableNewlyEquipped.put(key, ref.inventory().getStack(index).copy());
      }

      if (serverSide && (!reusableContentUpdates.isEmpty() || !trinkets.getTrackingUpdates().isEmpty())) {
        for (TrinketInventory inv : trinkets.getTrackingUpdates()) {
          reusableSyncMap.put(inv.getSlotType().getId(), inv.getSyncTag());
        }

        SyncInventoryPayload packet = new SyncInventoryPayload(
          this.getId(),
          reusableContentUpdates.isEmpty() ? Map.of() : reusableContentUpdates,
          reusableSyncMap
        );

        for (ServerPlayerEntity player : PlayerLookup.tracking(entity)) {
          ServerPlayNetworking.send(player, packet);
        }

        if (entity instanceof ServerPlayerEntity) {
          ServerPlayerEntity serverPlayer = (ServerPlayerEntity) entity;
          ServerPlayNetworking.send(serverPlayer, packet);
          if (!trinkets.getTrackingUpdates().isEmpty()) {
            ((TrinketPlayerScreenHandler) serverPlayer.playerScreenHandler).trinkets$updateTrinketSlots(false);
          }
        }

        trinkets.getTrackingUpdates().clear();
      }

      lastEquippedTrinkets.clear();
      lastEquippedTrinkets.putAll(reusableNewlyEquipped);
    });
  }

  @Unique
  private ItemStack getOldStack(SlotType type, int index) {
    return lastEquippedTrinkets.getOrDefault(type.getGroup() + "/" + type.getName() + "/" + index, ItemStack.EMPTY);
  }

  @Unique
  private void handleModifiers(LivingEntity entity, TrinketComponent trinkets, SlotReference ref,
                               ItemStack oldStack, ItemStack newStack,
                               Multimap<String, EntityAttributeModifier> slotMap,
                               Set<RegistryEntry<EntityAttribute>> toRemove) {
    removeModifiers(entity, trinkets, oldStack, ref, slotMap, toRemove);
    addModifiers(entity, trinkets, newStack, ref, slotMap, toRemove);
  }

  @Unique
  private void removeModifiers(LivingEntity entity, TrinketComponent trinkets, ItemStack stack, SlotReference ref,
                               Multimap<String, EntityAttributeModifier> slotMap,
                               Set<RegistryEntry<EntityAttribute>> toRemove) {
    if (stack.isEmpty()) return;

    Multimap<RegistryEntry<EntityAttribute>, EntityAttributeModifier> modifiersMap = TrinketModifiers.get(stack, ref, entity);
    if (modifiersMap.isEmpty()) return;

    slotMap.clear();
    toRemove.clear();

    // Collect SlotEntityAttributes and move to slotMap
    for (RegistryEntry<EntityAttribute> attr : modifiersMap.keySet()) {
      if (attr.hasKeyAndValue() && attr.value() instanceof SlotAttributes.SlotEntityAttribute slotAttr) {
        slotMap.putAll(slotAttr.slot, modifiersMap.get(attr));
        toRemove.add(attr);
      }
    }

    // Remove SlotEntityAttributes from original map
    for (RegistryEntry<EntityAttribute> attr : toRemove) {
      modifiersMap.removeAll(attr);
    }

    // Remove remaining modifiers from entity
    modifiersMap.asMap().forEach((attribute, modifiers) -> {
      EntityAttributeInstance instance = entity.getAttributes().getCustomInstance(attribute);
      if (instance != null) {
        modifiers.forEach(mod -> instance.removeModifier(mod.id()));
      }
    });

    trinkets.removeModifiers(slotMap);
  }

  @Unique
  private void addModifiers(LivingEntity entity, TrinketComponent trinkets, ItemStack stack, SlotReference ref,
                            Multimap<String, EntityAttributeModifier> slotMap,
                            Set<RegistryEntry<EntityAttribute>> toRemove) {
    if (stack.isEmpty()) return;

    Multimap<RegistryEntry<EntityAttribute>, EntityAttributeModifier> modifiersMap = TrinketModifiers.get(stack, ref, entity);
    if (modifiersMap.isEmpty()) return;

    slotMap.clear();
    toRemove.clear();

    // Collect SlotEntityAttributes and move to slotMap
    for (RegistryEntry<EntityAttribute> attr : modifiersMap.keySet()) {
      if (attr.hasKeyAndValue() && attr.value() instanceof SlotAttributes.SlotEntityAttribute slotAttr) {
        slotMap.putAll(slotAttr.slot, modifiersMap.get(attr));
        toRemove.add(attr);
      }
    }

    // Remove SlotEntityAttributes from original map
    for (RegistryEntry<EntityAttribute> attr : toRemove) {
      modifiersMap.removeAll(attr);
    }

    // Add remaining modifiers to entity temporarily
    modifiersMap.asMap().forEach((attribute, modifiers) -> {
      EntityAttributeInstance instance = entity.getAttributes().getCustomInstance(attribute);
      if (instance != null) {
        modifiers.forEach(mod -> {
          instance.removeModifier(mod.id());
          instance.addTemporaryModifier(mod);
        });
      }
    });

    trinkets.addTemporaryModifiers(slotMap);
  }

}
