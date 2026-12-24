package com.meowvd.studio;

interface IMeowShellService {
    void destroy() = 16777114;
    String execCommand(String command);
    int getUid();
    boolean startDaemon(String dexPath, String listenAddr);
    boolean stopDaemon();
    boolean isDaemonRunning();
}
