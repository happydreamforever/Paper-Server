package net.solecraft.neb;

import org.junit.platform.suite.api.*;
@Suite
@SelectClasses({NebWireTest.class, NebPipelineTest.class})
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class NebTestSuite {}
