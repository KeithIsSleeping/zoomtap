// IUserService.aidl
package com.screenkeys.app;

interface IUserService {
    void destroy() = 16777114; // Destroy method defined by Shizuku server
    void exit() = 1;
    boolean injectKey(int keyCode) = 2;
    boolean injectText(String text) = 3;
}
