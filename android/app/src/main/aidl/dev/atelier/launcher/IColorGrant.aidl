package dev.atelier.launcher;

interface IColorGrant {
    void destroy() = 16777114;
    boolean grant(int userId) = 1;
}
