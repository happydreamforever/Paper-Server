@echo off
setlocal
cd /d "%~dp0..\.."
call gradlew.bat applyPatches --no-daemon --no-configuration-cache
if errorlevel 1 exit /b 1
call gradlew.bat :paper-server:test --tests net.solecraft.chunkcache.protocol.CacheTestSuite :paper-server:createMojmapBundlerJar --no-daemon --no-configuration-cache
if errorlevel 1 exit /b 1
echo Server tests passed. Use paper-server\build\libs\paper-bundler-*-mojmap.jar.
