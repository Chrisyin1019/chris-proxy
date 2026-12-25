package hk.chris.proxy;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.nekohasekai.libbox.Libbox;
import java.util.Collections;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.*;

@RunWith(AndroidJUnit4.class)
public final class ProxyHealthDeviceTest {
    @Test public void goAcceptsAuthenticatedProbeAndWifiException() throws Exception {
        LibboxRuntime.ensureSetup(ApplicationProvider.getApplicationContext());
        ProxyProfile node = ProxyProfileParser.parse("hy2://demo@node.example:443#Test");
        Policy policy = new Policy(Policy.Mode.PROXY_BLACKLIST, Collections.singleton("lab"),
                Collections.emptySet(), Collections.emptySet(), Collections.emptySet());
        for (Routing.Mode mode : Routing.Mode.values()) {
            Routing routing = Routing.defaults().withMode(mode);
            JSONObject box = new JSONObject(SingBoxConfig.build(Collections.singletonList(node),
                    node, policy, routing, Collections.emptyMap(), Collections.emptyMap()));
            new ProbePlan(36214, "unit", "test", ProbePlan.target(box.getJSONObject("route"), routing),
                    policy.directSsids).install(box);
            Libbox.checkConfig(box.toString());
        }
    }

    @Test public void goAcceptsSharedPackageRulesWithEachAdScope() throws Exception {
        LibboxRuntime.ensureSetup(ApplicationProvider.getApplicationContext());
        ProxyProfile node = ProxyProfileParser.parse("hy2://demo@node.example:443#Test");
        String pkg = "example.selected";
        RouteRule rule = new RouteRule(RouteRule.Match.PACKAGE, pkg, RouteRule.TARGET_PROXY);
        AppRoute app = new AppRoute(AppRoute.Path.PROXY, AppRoute.Family.BOTH);
        for (Policy.AdScope scope : Policy.AdScope.values()) {
            Policy policy = new Policy(null, null, null, null, Collections.singleton("ads.example"), "", scope);
            String manual = SingBoxConfig.build(Collections.singletonList(node), node, policy,
                    Routing.defaults().withRules(Collections.singletonList(rule)), Collections.emptyMap(),
                    Collections.emptyMap());
            String selected = SingBoxConfig.build(Collections.singletonList(node), node, policy,
                    Routing.defaults(), Collections.emptyMap(), Collections.singletonMap(pkg, app));
            org.junit.Assert.assertEquals(manual, selected);
            Libbox.checkConfig(selected);
        }
    }

    @Test public void tabsStayVisibleAndSelectionSurvivesRecreation() {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            for (int id : new int[]{R.id.tab_nodes, R.id.tab_rules, R.id.tab_logs, R.id.tab_settings, R.id.tab_home}) {
                onView(withId(id)).check(matches(isDisplayed())).perform(click());
                onView(withId(id)).check(matches(isSelected()));
            }
            onView(withId(R.id.tab_rules)).perform(click());
            scenario.recreate();
            onView(withId(R.id.tab_rules)).check(matches(isSelected()));
            onView(withText("分流規則")).check(matches(isDisplayed()));
        }
    }
}
