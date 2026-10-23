package net.solecraft.logging;

import org.junit.platform.suite.api.*;

@Suite
@SelectClasses({PlayerActionLoggerTest.class, io.papermc.paper.plugin.manager.PlayerActionDispatchTest.class})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class PlayerActionLogTestSuite {}
