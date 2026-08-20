package com.rahulreigns.surgeshield;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class SurgeShieldTest {
    @Test @Timeout(60)
    void regressionSuite() throws Exception { Checks.main(new String[0]); }
}
