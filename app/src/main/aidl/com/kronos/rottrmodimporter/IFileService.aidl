package com.kronos.rottrmodimporter;

interface IFileService {
    String[] listNames(String path) = 1;
    boolean exists(String path) = 2;
    long length(String path) = 3;
    ParcelFileDescriptor open(String path, String mode) = 4;
    boolean delete(String path) = 5;
    long lastModified(String path) = 6;
    boolean rename(String oldPath, String newPath) = 7;
    long freeSpace(String path) = 8;
    void destroy() = 16777114;
}
