package com.elfmcys.ysm.client.compat.tacz.fp;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Optional;

/** Optional LR item/display adapters. All lookup is done once, using the game's class loader. */
public final class LrHandPose {
    private record Entry(MethodHandle of, MethodHandle id, MethodHandle display, Class<?> type, MethodHandle machine) {}
    private static final MethodType FN=MethodType.methodType(Object.class,Object.class);
    private static final Entry[] TYPES=load();
    private static Entry[] load() {
        try {
            var l=LrHandPose.class.getClassLoader();
            var lookup=MethodHandles.publicLookup();
            var stack=Class.forName("net.minecraft.world.item.ItemStack",false,l);
            var api=Class.forName("me.xjqsh.lrtactical.api.LrTacticalAPI",false,l);
            String[] items={"IThrowable","IMeleeWeapon","IConsumable"},names={"Throwable","Melee","Consumable"};
            Entry[] entries=new Entry[items.length];
            for(int i=0;i<items.length;i++) {
                var it=Class.forName("me.xjqsh.lrtactical.api.item."+items[i],false,l);
                var type=Class.forName("me.xjqsh.lrtactical.client.resource.display."+names[i]+"DisplayInstance",false,l);
                entries[i]=new Entry(lookup.unreflect(it.getMethod("of",stack)).asType(FN),
                    lookup.unreflect(it.getMethod("getId",stack)).asType(MethodType.methodType(Object.class,Object.class,Object.class)),
                    lookup.unreflect(api.getMethod("get"+names[i]+"Display",stack)).asType(FN),type,
                    lookup.unreflect(type.getMethod("getStateMachine")).asType(FN));
            }
            return entries;
        } catch(ClassNotFoundException missing){return new Entry[0];}
        catch(ReflectiveOperationException | LinkageError failure){
            com.mojang.logging.LogUtils.getLogger().warn("Unsupported LR Tactical display API; optional hand pose adapter disabled", failure);
            return new Entry[0];
        }
    }
    public static net.minecraft.resources.ResourceLocation id(Object stack, net.minecraft.resources.ResourceLocation original) {
        if (original != null) return original;
        try {
            for (var entry : TYPES) {
                Object item = entry.of.invokeExact(stack);
                if (item != null) return (net.minecraft.resources.ResourceLocation)(Object)entry.id.invokeExact(item, stack);
            }
        } catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("LR Tactical item identity lookup failed", failure); }
        return null;
    }
    public static Object display(MethodHandle gun,Object stack) throws Throwable {
        Object result=gun.invokeExact(stack);
        if(((Optional<?>)result).isPresent())return result;
        for(var e:TYPES)if((Object)e.of.invokeExact(stack)!=null)return e.display.invokeExact(stack);
        return result;
    }
    public static Object machine(MethodHandle gun,Object display) throws Throwable {
        for(var e:TYPES)if(e.type.isInstance(display))return e.machine.invokeExact(display);
        return gun.invokeExact(display);
    }
}
