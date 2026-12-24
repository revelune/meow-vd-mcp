package com.meowvd.studio;

interface IMeowShellService {
    void destroy() = 16777114;
    int getUid() = 1;
    String exec(String cmd) = 2;
    boolean writeFile(String path, in byte[] data, String mode) = 3;
}
