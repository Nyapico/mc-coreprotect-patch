package net.coreprotect.listener.player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/**
 * Speeds up the "same as the last aborted hopper move?" check without changing its result.
 *
 * The original check is
 *
 * <pre>
 * ((Set) lastAbort[0]).contains(item) &amp;&amp; Arrays.equals(destination.getContents(), (ItemStack[]) lastAbort[1])
 * </pre>
 *
 * Both halves end up in ItemStack.matches / hashItemAndComponents on the server's item stacks, which compare
 * every data component (lore, custom data ...) deeply. A hopper that is stuck in front of a container full of
 * unstackable items with long lore repeats that work on every attempt, although nothing has changed.
 *
 * This class remembers, per lastAbort entry, the result of each half together with the identity of the server
 * item stacks it was computed from. The result of both halves depends only on, for every stack involved:
 * the stack object, its item, its count and its component map (prototype + patch). The set and the snapshot
 * in lastAbort are never modified after they are published. So when all of these are the same objects / values
 * as when the result was computed, the result is the same, and it is returned without comparing components.
 *
 * The component patch of a stack can be mutated in place only while its copy-on-write flag is off. Before a
 * result is remembered, the stack's component map is copied once (PatchedDataComponentMap#copy), which turns the
 * flag on. From then on every mutation (set / remove / applyPatch / restorePatch / clearPatch) first replaces the
 * patch map with a new object, and ItemStack#setItem replaces the component map, so any change is visible as a
 * different reference and the result is computed again the original way.
 *
 * Anything unexpected (not a CraftItemStack, reflection unavailable on this server) falls back to the original
 * comparison, so the behaviour is never different from upstream, only slower.
 */
final class HopperAbortCache {

    private static final int MAX_MEMBER_ENTRIES = 512;

    private static final boolean ENABLED;
    private static final boolean VERIFY = Boolean.getBoolean("coreprotect.hopfix.verify");
    private static final Class<?> CRAFT_ITEM_STACK;
    private static final MethodHandle HANDLE; // CraftItemStack.handle
    private static final MethodHandle ITEM; // ItemStack.item
    private static final MethodHandle COUNT; // ItemStack.count
    private static final MethodHandle COMPONENTS; // ItemStack.components
    private static final MethodHandle PATCH; // PatchedDataComponentMap.patch
    private static final MethodHandle COPY_COMPONENTS; // PatchedDataComponentMap.copy()

    static final AtomicLong VERIFY_CHECKS = new AtomicLong();
    static final AtomicLong VERIFY_MISMATCHES = new AtomicLong();

    // keyed by the lastAbort array itself (arrays use identity equals/hashCode), so an entry disappears together
    // with the lastAbort it belongs to
    private static final Map<Object[], Memo> MEMOS = Collections.synchronizedMap(new WeakHashMap<>());

    static {
        boolean enabled = false;
        Class<?> craftItemStack = null;
        MethodHandle handle = null;
        MethodHandle item = null;
        MethodHandle count = null;
        MethodHandle components = null;
        MethodHandle patch = null;
        MethodHandle copyComponents = null;
        try {
            ClassLoader loader = Bukkit.getServer().getClass().getClassLoader();
            String craftPackage = Bukkit.getServer().getClass().getPackage().getName();
            craftItemStack = Class.forName(craftPackage + ".inventory.CraftItemStack", false, loader);
            Class<?> nmsItemStack = Class.forName("net.minecraft.world.item.ItemStack", false, loader);
            Class<?> patchedMap = Class.forName("net.minecraft.core.component.PatchedDataComponentMap", false, loader);

            // all handles are adapted to (Object)Object / (Object)int and called with invokeExact
            MethodType objectToObject = MethodType.methodType(Object.class, Object.class);
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            handle = lookup.unreflectGetter(accessible(craftItemStack.getDeclaredField("handle"))).asType(objectToObject);
            item = lookup.unreflectGetter(accessible(nmsItemStack.getDeclaredField("item"))).asType(objectToObject);
            count = lookup.unreflectGetter(accessible(nmsItemStack.getDeclaredField("count"))).asType(MethodType.methodType(int.class, Object.class));
            Field componentsField = accessible(nmsItemStack.getDeclaredField("components"));
            if (componentsField.getType() != patchedMap) {
                throw new IllegalStateException("unexpected type of ItemStack.components: " + componentsField.getType());
            }
            components = lookup.unreflectGetter(componentsField).asType(objectToObject);
            patch = lookup.unreflectGetter(accessible(patchedMap.getDeclaredField("patch"))).asType(objectToObject);
            copyComponents = lookup.unreflect(accessible(patchedMap.getDeclaredMethod("copy"))).asType(objectToObject);
            enabled = !Boolean.getBoolean("coreprotect.hopfix.disable");
        }
        catch (Throwable e) {
            Bukkit.getLogger().warning("[CoreProtect] hopfix: hopper check cache disabled, using the original comparison (" + e + ")");
        }

        ENABLED = enabled;
        CRAFT_ITEM_STACK = craftItemStack;
        HANDLE = handle;
        ITEM = item;
        COUNT = count;
        COMPONENTS = components;
        PATCH = patch;
        COPY_COMPONENTS = copyComponents;
        if (VERIFY) {
            Bukkit.getLogger().info("[CoreProtect] hopfix: verify mode, every cached hopper check is compared with the original comparison");
        }
    }

    private HopperAbortCache() {
        throw new IllegalStateException("Utility class");
    }

    private static <T extends java.lang.reflect.AccessibleObject> T accessible(T object) {
        object.setAccessible(true);
        return object;
    }

    /**
     * Returns exactly what the original check returns:
     * {@code ((Set) lastAbort[0]).contains(item) && Arrays.equals(destination.getContents(), (ItemStack[]) lastAbort[1])}
     */
    static boolean matchesLastAbort(Object[] lastAbort, ItemStack item, Inventory destination) {
        if (!ENABLED) {
            return original(lastAbort, item, destination);
        }

        boolean result;
        try {
            result = cached(lastAbort, item, destination);
        }
        catch (Throwable e) {
            return original(lastAbort, item, destination);
        }

        if (VERIFY) {
            long checks = VERIFY_CHECKS.incrementAndGet();
            boolean expected = original(lastAbort, item, destination);
            if (expected != result) {
                long mismatches = VERIFY_MISMATCHES.incrementAndGet();
                Bukkit.getLogger().warning("[CoreProtect] hopfix: verify mismatch #" + mismatches + " cached=" + result + " original=" + expected + " item=" + item);
            }
            if (checks % 100000 == 0) {
                Bukkit.getLogger().info("[CoreProtect] hopfix: verify " + checks + " checks, " + VERIFY_MISMATCHES.get() + " mismatches");
            }
            return expected;
        }

        return result;
    }

    private static boolean original(Object[] lastAbort, ItemStack item, Inventory destination) {
        ItemStack[] destinationContents = destination.getContents();
        return ((Set<?>) lastAbort[0]).contains(item) && Arrays.equals(destinationContents, (ItemStack[]) lastAbort[1]);
    }

    private static boolean cached(Object[] lastAbort, ItemStack item, Inventory destination) throws Throwable {
        Memo memo = MEMOS.get(lastAbort);
        if (memo == null) {
            memo = new Memo();
            MEMOS.put(lastAbort, memo);
        }

        if (!memo.contains((Set<?>) lastAbort[0], item)) {
            return false;
        }

        return memo.destinationEquals(destination.getContents(), (ItemStack[]) lastAbort[1]);
    }

    private static Object handleOf(ItemStack itemStack) throws Throwable {
        if (itemStack == null || itemStack.getClass() != CRAFT_ITEM_STACK) {
            return null;
        }
        return (Object) HANDLE.invokeExact((Object) itemStack);
    }

    /** The state of one server item stack that ItemStack.matches / hashItemAndComponents depend on. */
    private static final class StackState {
        private final Object item;
        private final int count;
        private final Object components;
        private final Object patch;

        private StackState(Object handle) throws Throwable {
            Object componentMap = (Object) COMPONENTS.invokeExact(handle);
            if (componentMap != null) {
                // turn copy-on-write on, so that any later change to the patch replaces the patch object
                Object unused = (Object) COPY_COMPONENTS.invokeExact(componentMap);
            }
            this.item = (Object) ITEM.invokeExact(handle);
            this.count = (int) COUNT.invokeExact(handle);
            this.components = componentMap;
            this.patch = componentMap != null ? (Object) PATCH.invokeExact(componentMap) : null;
        }

        private boolean unchanged(Object handle) throws Throwable {
            if ((Object) ITEM.invokeExact(handle) != item || (int) COUNT.invokeExact(handle) != count) {
                return false;
            }
            Object componentMap = (Object) COMPONENTS.invokeExact(handle);
            if (componentMap != components) {
                return false;
            }
            return componentMap == null || (Object) PATCH.invokeExact(componentMap) == patch;
        }
    }

    private static final class Member {
        private final StackState state;
        private final boolean result;

        private Member(StackState state, boolean result) {
            this.state = state;
            this.result = result;
        }
    }

    private static final class Memo {
        // moved item (server stack) -> was it in lastAbort[0]
        private final Map<Object, Member> members = new IdentityHashMap<>();

        // destination contents (server stacks, null for empty slots) -> was it equal to lastAbort[1]
        private Object[] destinationHandles;
        private StackState[] destinationStates;
        private boolean destinationResult;

        private synchronized boolean contains(Set<?> movedItems, ItemStack item) throws Throwable {
            Object handle = handleOf(item);
            if (handle != null) {
                Member member = members.get(handle);
                if (member != null && member.state.unchanged(handle)) {
                    return member.result;
                }
            }

            boolean result = movedItems.contains(item);
            if (handle != null) {
                if (members.size() >= MAX_MEMBER_ENTRIES) {
                    members.clear();
                }
                members.put(handle, new Member(new StackState(handle), result));
            }
            return result;
        }

        private synchronized boolean destinationEquals(ItemStack[] contents, ItemStack[] snapshot) throws Throwable {
            Object[] handles = new Object[contents.length];
            boolean cacheable = true;
            for (int i = 0; i < contents.length; i++) {
                ItemStack itemStack = contents[i];
                if (itemStack != null) {
                    Object handle = handleOf(itemStack);
                    if (handle == null) {
                        cacheable = false;
                        break;
                    }
                    handles[i] = handle;
                }
            }

            if (!cacheable) {
                destinationHandles = null;
                destinationStates = null;
                return Arrays.equals(contents, snapshot);
            }

            if (destinationHandles != null && destinationHandles.length == handles.length) {
                boolean unchanged = true;
                for (int i = 0; i < handles.length; i++) {
                    Object handle = handles[i];
                    if (handle != destinationHandles[i] || (handle != null && !destinationStates[i].unchanged(handle))) {
                        unchanged = false;
                        break;
                    }
                }
                if (unchanged) {
                    return destinationResult;
                }
            }

            boolean result = Arrays.equals(contents, snapshot);
            StackState[] states = new StackState[handles.length];
            for (int i = 0; i < handles.length; i++) {
                if (handles[i] != null) {
                    states[i] = new StackState(handles[i]);
                }
            }
            destinationHandles = handles;
            destinationStates = states;
            destinationResult = result;
            return result;
        }
    }
}
