package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.ExpressionProtocol;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.proto.network.ConfigActionEventProto;
import java.util.function.Supplier;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.api.distmarker.OnlyIn;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** Keeps client capability types out of common handler verification on dedicated servers. */
@OnlyIn(Dist.CLIENT)
final class ClientControlHandler {
    private ClientControlHandler() {}

    static void handleConfigAction(ConfigActionEventProto message, Supplier<IPayloadContext> contextSupplier) {
        var context = contextSupplier.get();
        if (ExpressionProtocol.validConfigAction(message.action()))
            ClientNetworkIngress.submitState(context.connection(), message,
                (protocol, owner, trace) -> owner.configAction(message, trace));
        else
            NetworkTrace.dropped(NetworkHandler.receiveTrace(context), MessageDirection.SERVER_TO_CLIENT, message,
                "invalid-config-action");

    }
}
