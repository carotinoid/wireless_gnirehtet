package io.github.gys0821.wgni;

import android.os.Bundle;

interface ITestLink {
    Bundle open(IBinder owner) = 1;
    void close(IBinder owner) = 2;
    boolean activate(IBinder owner) = 3;
    // Reserved by Shizuku for UserService teardown.
    oneway void destroy() = 16777114;
}
