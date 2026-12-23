package nebulaserver;

import nebulaserver.bootstrap.FirstRunSetupTest;
import nebulaserver.bootstrap.ServerConfigTest;
import nebulaserver.network.GameDataTest;
import nebulaserver.network.OfflineLoginTest;
import nebulaserver.network.PacketFramingTest;
import nebulaserver.network.VarNumbersTest;

public final class AllTests {
    private AllTests() {
    }

    public static void main(String[] args) throws Exception {
        VarNumbersTest.run();
        PacketFramingTest.run();
        FirstRunSetupTest.run();
        ServerConfigTest.run();
        DataFormatTest.run();
        GameDataTest.run();
        OfflineLoginTest.run();
        System.out.println("All tests passed.");
    }
}
