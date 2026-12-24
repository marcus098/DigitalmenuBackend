package com.modules.mainapp.entitlement;

import com.modules.authmodule.model.subscription.AppModule;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ModuleAccessRulesTest {

    @Test
    void endpointDiBaseSonoLiberi() {
        assertNull(ModuleAccessRules.required("/api/products/add"));
        assertNull(ModuleAccessRules.required("/api/categories"));
        assertNull(ModuleAccessRules.required("/api/style/update"));
        assertNull(ModuleAccessRules.required("/api/entitlements"));
        assertNull(ModuleAccessRules.required("/api/public/entitlements/damario"));
        assertNull(ModuleAccessRules.required("/api/users/updateData"));
        assertNull(ModuleAccessRules.required("/api/translations/languages"));
    }

    @Test
    void ogniGruppoChiedeIlSuoModulo() {
        assertArrayEquals(new AppModule[]{AppModule.SALA}, ModuleAccessRules.required("/api/tables/add"));
        assertArrayEquals(new AppModule[]{AppModule.SALA}, ModuleAccessRules.required("/api/public/sessions/table/3"));
        assertArrayEquals(new AppModule[]{AppModule.SALA, AppModule.ONLINE}, ModuleAccessRules.required("/api/orders/changeStatus"));
        assertArrayEquals(new AppModule[]{AppModule.SALA, AppModule.ONLINE}, ModuleAccessRules.required("/api/printers"));
        assertArrayEquals(new AppModule[]{AppModule.ONLINE}, ModuleAccessRules.required("/api/reservations/range"));
        assertArrayEquals(new AppModule[]{AppModule.ONLINE}, ModuleAccessRules.required("/api/public/orders/takeaway/damario"));
        assertArrayEquals(new AppModule[]{AppModule.ONLINE}, ModuleAccessRules.required("/api/public/payments/config/damario"));
        assertArrayEquals(new AppModule[]{AppModule.LOYALTY}, ModuleAccessRules.required("/api/cards/list"));
        assertArrayEquals(new AppModule[]{AppModule.AI}, ModuleAccessRules.required("/api/ai/insights"));
    }

    @Test
    void dispositiviEWebhookNonSonoControllati() {
        assertNull(ModuleAccessRules.required("/api/printers/cloudprnt/abc"));
        assertNull(ModuleAccessRules.required("/api/printers/bridge/abc/next"));
        assertNull(ModuleAccessRules.required("/api/payments/webhook/stripe/12"));
    }

    @Test
    void ridareISoldiERegistrareUnPagamentoGiaFattoRestaPossibile() {
        assertNull(ModuleAccessRules.required("/api/payments/12/refund"));
        assertNull(ModuleAccessRules.required("/api/payments/12/cancel"));
        assertNull(ModuleAccessRules.required("/api/payments/by-comand/abc_1"));
        assertNull(ModuleAccessRules.required("/api/public/payments/sumup/damario/sync/co_1"));
        for (String path : new String[]{"/api/payments", "/api/payments/provider/active", "/api/payments/settings",
                "/api/payments/x/refund", "/api/public/payments/intent/damario"}) {
            assertArrayEquals(new AppModule[]{AppModule.ONLINE}, ModuleAccessRules.required(path), path);
        }
    }

    @Test
    void unPrefissoSimileNonCombacia() {
        assertNull(ModuleAccessRules.required("/api/tablesomething"));
        assertNull(ModuleAccessRules.required("/api/public/cards/ABC"));
    }
}
