package dev.jelly.sentinel.car;

// Serviço rodando como shell (uid 2000) via Shizuku UserService: consegue
// chamar APIs/comandos privilegiados que o app não tem — hotspot do sistema
// e controle do perfil A2DP.
interface ICarShellService {
    int startSoftap();
    int stopSoftap();
    boolean setA2dpConnected(String address, boolean connect);
}
