package com.pocketai.app;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
interface IStorageWorker {
    Bundle request(int operation, in Bundle arguments);
    Bundle load(in Bundle arguments, in ParcelFileDescriptor model);
    oneway void cancel();
    oneway void setThreads(int threads);
}
