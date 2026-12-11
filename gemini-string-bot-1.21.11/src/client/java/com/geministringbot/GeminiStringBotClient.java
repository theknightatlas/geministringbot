package com.geministringbot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

public class GeminiStringBotClient implements ClientModInitializer {

    private static final StringBotManager MANAGER = new StringBotManager();

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(MANAGER::onClientTick);

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("stringbot")
                .then(ClientCommandManager.literal("start")
                    .executes(context -> {
                        MANAGER.start(context.getSource().getClient());
                        return 1;
                    })
                )
                .then(ClientCommandManager.literal("stop")
                    .executes(context -> {
                        MANAGER.stop(context.getSource().getClient(), "Stopped by user.");
                        return 1;
                    })
                )
                .then(ClientCommandManager.literal("status")
                    .executes(context -> {
                        MANAGER.printStatus(context.getSource().getClient());
                        return 1;
                    })
                )
                .then(ClientCommandManager.literal("rescan")
                    .executes(context -> {
                        MANAGER.rescan(context.getSource().getClient());
                        return 1;
                    })
                )
            );
        });
    }
}
