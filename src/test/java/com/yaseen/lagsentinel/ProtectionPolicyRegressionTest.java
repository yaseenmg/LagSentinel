package com.yaseen.lagsentinel;

/** Regression for the invariant that no TEST or external control path can change supervised fault state. */
public final class ProtectionPolicyRegressionTest {
    private static int checks;

    private ProtectionPolicyRegressionTest() {}

    public static void main(String[] args) {
        SelfSupervisor.reset();
        FaultInjector.reset();
        SubSystemGuard.reset();
        OperatingMode.resetForTest();

        try {
            check("disable request is refused in diagnostic mode",
                    !FaultInjector.disable("policy_probe", 30L, "regression"));
            check("diagnostic refusal leaves registry unchanged",
                    !FaultInjector.isDisabled("policy_probe"));

            OperatingMode.armTest("protection_policy_regression", "verify_refusal_only");
            check("disable request is refused in TEST",
                    !FaultInjector.disable("policy_probe", 30L, "regression_test_mode"));
            check("TEST refusal leaves registry unchanged",
                    !FaultInjector.isDisabled("policy_probe"));
            check("enable request is refused in TEST",
                    !FaultInjector.enable("policy_probe"));
            check("no fault state exists after all refused requests",
                    FaultInjector.snapshot().isEmpty());
        } finally {
            OperatingMode.resetForTest();
            SubSystemGuard.reset();
            FaultInjector.reset();
            SelfSupervisor.reset();
        }

        System.out.println("PROTECTION_POLICY_REGRESSION PASS checks=" + checks);
    }

    private static void check(String description, boolean passed) {
        checks++;
        if (!passed) throw new AssertionError(description);
        System.out.println("PASS " + description);
    }
}
