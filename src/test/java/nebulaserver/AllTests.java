package nebulaserver;

import nebulaserver.bootstrap.DataProvisionerTest;
import nebulaserver.bootstrap.EulaTest;
import nebulaserver.bootstrap.FirstRunSetupTest;
import nebulaserver.bootstrap.ServerConfigTest;
import nebulaserver.network.ChunkDataTest;
import nebulaserver.network.GameDataTest;
import nebulaserver.network.MultiplayerTest;
import nebulaserver.network.OfflineLoginTest;
import nebulaserver.network.OnlineLoginTest;
import nebulaserver.network.PacketFramingTest;
import nebulaserver.network.PacketLayoutTest;
import nebulaserver.network.RegistrySyncDataTest;
import nebulaserver.network.SavingTest;
import nebulaserver.network.StartupFailureLoggingTest;
import nebulaserver.network.VarNumbersTest;
import nebulaserver.world.FlatWorldTest;
import nebulaserver.world.WorldStorageTest;

public final class AllTests {
    private AllTests() {
    }

    public static void main(String[] args) throws Exception {
        VarNumbersTest.run();
        PacketFramingTest.run();
        EulaTest.run();
        FirstRunSetupTest.run();
        ServerConfigTest.run();
        DataFormatTest.run();
        GameDataTest.run();
        DataProvisionerTest.run();
        OfflineLoginTest.run();
        OnlineLoginTest.run();
        PacketLayoutTest.run();
        MultiplayerTest.run();
        ChunkDataTest.run();
        RegistrySyncDataTest.run();
        FlatWorldTest.run();
        WorldStorageTest.run();
        SavingTest.run();
        StartupFailureLoggingTest.run();
        System.out.println("All tests passed.");
    }
}
