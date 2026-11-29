package com.lowdragmc.photon;

import com.lowdragmc.lowdraglib2.Platform;
import com.lowdragmc.photon.client.PhotonClientProxy;
import com.lowdragmc.photon.client.compat.iris.IrisCompat;
import com.lowdragmc.photon.client.util.PhotonPaths;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


@Mod(Photon.MOD_ID)
public class Photon {
    public static final String MOD_ID = "photon";
    public static final String NAME = "Photon";
    public static final Logger LOGGER = LoggerFactory.getLogger(NAME);

    public Photon() {
        // Start the independent file diagnostic before registering Photon systems. If startup fails
        // early, the last completed phase remains in <server>/photon/diagnostics/server-startup.txt.
        PhotonServerDiagnostics.begin();
        IEventBus eventBus = FMLJavaModLoadingContext.get().getModEventBus();
        eventBus.addListener(PhotonServerDiagnostics::onCommonSetup);
        eventBus.addListener(PhotonServerDiagnostics::onLoadComplete);
        PhotonServerDiagnostics.mark("Photon constructor preparing registries and proxies");
        Photon.init();
        PhotonServerDiagnostics.mark("Photon.init completed");
        if (FMLEnvironment.dist == Dist.CLIENT) {
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> PhotonClientProxy.init(eventBus));
        } else {
            new PhotonCommonProxy(eventBus);
        }
        PhotonServerDiagnostics.mark("Photon mod constructor completed");
    }

    public static void init() {
        LOGGER.info("{} is initializing on platform: {}", NAME, Platform.platformName());
        PhotonPaths.ensureDirectories();
    }

    public static ResourceLocation id(String path) {
        return new ResourceLocation(MOD_ID, path);
    }

    /** @see com.lowdragmc.photon.client.compat.iris.IrisCompat */
    public static boolean isUsingShaderPack() {
        return FMLEnvironment.dist == Dist.CLIENT && IrisCompat.isUsingShaderPack();
    }
}
