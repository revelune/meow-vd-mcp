package com.meowvd.studio;

interface IMeowShellService {
    void destroy() = 16777114;
    String execCommand(String command) = 1;
    int getUid() = 2;
    boolean startDaemon(String dexPath, String listenAddr) = 3;
    boolean stopDaemon() = 4;
    boolean isDaemonRunning() = 5;
}
