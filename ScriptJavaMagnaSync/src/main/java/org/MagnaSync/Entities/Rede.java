package org.MagnaSync.Entities;

import oshi.SystemInfo;
import oshi.hardware.NetworkIF;

public class Rede {
    public static Long lerVelocidadeMbps() {
        SystemInfo sistema = new SystemInfo();
        for (NetworkIF placa : sistema.getHardware().getNetworkIFs()) {
            placa.updateAttributes();
            if (placa.getSpeed() > 0) {
                return placa.getSpeed() / 1_000_000;
            }
        }
        return null;
    }
}
