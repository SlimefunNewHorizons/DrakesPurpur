package org.purpurmc.purpur.mods.contraption;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

@Suite(failIfNoTests = false)
@IncludeTags("AllFeatures")
@SelectPackages("org.purpurmc.purpur.mods.contraption")
@ConfigurationParameter(key = "TestSuite", value = "AllFeatures")
public class ContraptionTestSuite {
}
