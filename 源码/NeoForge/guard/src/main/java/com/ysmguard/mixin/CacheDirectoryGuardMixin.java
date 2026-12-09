package com.ysmguard.mixin;

import com.elfmcys.ysm.model.storage.CacheDirectoryGuard;
import com.elfmcys.ysm.util.DirectoryAccess.CreatedFile;
import com.elfmcys.ysm.util.DirectoryAccess.ObservedDirectory;
import com.ysmguard.cache.CachePolicy;
import com.ysmguard.cache.EncryptedFileChannel;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * YSM reaches every object of a cache root (the local ysm/cache, or the global one, e.g. %LOCALAPPDATA%\ysm\cache on
 * Windows) through that root's CacheDirectoryGuard. Client only.
 * <ul>
 * <li>{@code fromObservation} (also behind {@code open}) makes the guard before YSM reads or writes any object there:
 * the first one per root in this process purges that root's unreadable objects ({@link CachePolicy#purge}).</li>
 * <li>Write side of the cache encryption: {@code reserve} creates the staging file {@code f/<pool>/s/<id>} that
 * AtomicSharedCache writes, validates through the same channel and renames into place; protected ones get the
 * encrypting channel.</li>
 * <li>Read side: {@code openRead} opens a published object (AtomicSharedCache#openRead: remote data, bakes, compiled
 * expressions, previews); protected ones get the decrypting channel.</li>
 * </ul>
 */
@Mixin(value = CacheDirectoryGuard.class, remap = false)
public abstract class CacheDirectoryGuardMixin {
    @Inject(method = "fromObservation", at = @At("RETURN"))
    private static void ysmguard$purge(ObservedDirectory rootObservation,
        CallbackInfoReturnable<CacheDirectoryGuard> cir) {
        CachePolicy.purge(cir.getReturnValue().root(), false);
    }

    @Inject(method = "reserve", at = @At("RETURN"), cancellable = true)
    private void ysmguard$encrypt(Path target, CallbackInfoReturnable<CreatedFile> cir) throws IOException {
        var created = cir.getReturnValue();
        if (created == null || !CachePolicy.protectedObject(created.path()))
            return;
        final FileChannel channel;
        try {
            channel = EncryptedFileChannel.open(created.channel(), true);
        } catch (IOException | RuntimeException failure) {
            // open closed the channel; the staging entry belongs to this reservation, so it goes too
            try {
                created.parent().delete(created.name(), created.identity());
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        cir.setReturnValue(new CreatedFile(channel, created.parent(), created.name(), created.identity()));
    }

    @Inject(method = "openRead", at = @At("RETURN"), cancellable = true)
    private void ysmguard$decrypt(Path target, CallbackInfoReturnable<FileChannel> cir) throws IOException {
        if (CachePolicy.protectedObject(target.toAbsolutePath()))
            cir.setReturnValue(EncryptedFileChannel.open(cir.getReturnValue(), false));
    }
}
