@echo off
setlocal
cd /d "%~dp0..\.."
call gradlew.bat applyPatches --no-daemon --no-configuration-cache
if errorlevel 1 exit /b 1
call gradlew.bat :paper-server:test --tests net.solecraft.neb.NebTestSuite --tests net.solecraft.chunkcache.protocol.CacheTestSuite --tests net.solecraft.logging.PlayerActionLogTestSuite :paper-server:createMojmapBundlerJar --no-daemon --no-configuration-cache
if errorlevel 1 exit /b 1
echo NEB tests passed. Use paper-server\build\libs\paper-bundler-*-mojmap.jar.
