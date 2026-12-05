package com.dualstack.lab;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import com.dualstack.lab.IDataListing;

interface IDataAccess {
    Bundle stat(String path) = 0;
    IDataListing list(String path) = 1;
    ParcelFileDescriptor open(String path, String mode) = 2;
    String create(String parent, String name, boolean directory) = 3;
    String rename(String path, String name) = 4;
    void delete(String path) = 5;
    void destroy() = 16777114;
}
