package com.modules.webfluxmodule.services;

import com.modules.common.dto.CategoryDto;
import com.modules.common.dto.IngredientDto;
import com.modules.common.dto.ProductDto;
import com.modules.common.mapper.IngredientMapper;
import com.modules.common.mapper.ProductMapper;
import com.modules.common.model.LongInteger;
import com.modules.common.utilities.LegacyJson;
import com.modules.common.utilities.Utilities;
import com.modules.webfluxmodule.models.ListToExport;
import com.modules.webfluxmodule.models.db.*;
import com.modules.webfluxmodule.repositories.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/** Catalogo del menu pubblico e del gestionale: ordine scelto dal ristoratore, ingredienti finiti compresi. */
class PublicMenuCatalogTest {

    private AllService service;

    @BeforeEach
    void setUp() {
        service = new AllService();
        Utilities utilities = new Utilities();
        ProductMapper productMapper = new ProductMapper();
        IngredientMapper ingredientMapper = new IngredientMapper();
        ReflectionTestUtils.setField(productMapper, "utilities", utilities);
        ReflectionTestUtils.setField(ingredientMapper, "utilities", utilities);

        AgencyR2dbc agency = new AgencyR2dbc("Pizzeria", "pizzeria");
        agency.setId(7L);
        WebfluxAgencyRepository agencies = repository("webfluxAgencyRepository", WebfluxAgencyRepository.class);
        when(agencies.findByNameAndDeleted("pizzeria", false)).thenReturn(Mono.just(agency));
        when(agencies.findByIdAndDeleted(7L, false)).thenReturn(Mono.just(agency));

        // Il database restituisce le righe senza un ordine preciso
        CategoryR2dbc dolci = new CategoryR2dbc(1, "Dolci", "", 7L, 3, true, "");
        CategoryR2dbc pizze = new CategoryR2dbc(2, "Pizze", "", 7L, 1, true, "");
        CategoryR2dbc bibite = new CategoryR2dbc(3, "Bibite", "", 7L, 2, true, "");
        WebfluxCategoryRepository categories = repository("webfluxCategoryRepository", WebfluxCategoryRepository.class);
        when(categories.findByIdAgencyAndDeleted(7L, false)).thenReturn(Flux.just(dolci, pizze, bibite));
        when(categories.findByIdAgencyAndDeletedAndAvailable(7L, false, true)).thenReturn(Flux.just(dolci, pizze, bibite));

        Flux<ProductR2dbc> rows = Flux.just(product(10, 3), product(11, 1), product(13, 2), product(12, 2));
        WebfluxProductRepository products = repository("webfluxProductRepository", WebfluxProductRepository.class);
        when(products.findAllByIdAgencyAndDeleted(7L, false)).thenReturn(rows);
        when(products.findAllByIdAgencyAndDeletedAndAvailable(7L, false, true)).thenReturn(rows);

        IngredientR2dbc mozzarella = new IngredientR2dbc();
        mozzarella.setId(5L);
        mozzarella.setName("Mozzarella");
        mozzarella.setAllergens("|7|");
        mozzarella.setAvailable(false); // segnata finita
        // La lettura dei soli disponibili non esiste più: ogni altra chiamata torna null e fa fallire la prova
        WebfluxIngredientRepository ingredients = repository("webfluxIngredientRepository", WebfluxIngredientRepository.class);
        when(ingredients.findByIdAgencyAndDeleted(7L, false)).thenReturn(Flux.just(mozzarella));

        when(repository("webfluxImageRepository", WebfluxImageRepository.class).findByIdAgencyAndDeleted(anyLong(), anyBoolean())).thenReturn(Flux.empty());
        when(repository("webfluxTableRepository", WebfluxTableRepository.class).findByIdAgencyAndDeleted(anyLong(), anyBoolean())).thenReturn(Flux.empty());
        when(repository("webfluxStyleRepository", WebfluxStyleRepository.class).findByIdAgency(anyLong())).thenReturn(Mono.just(new StyleR2dbc(1, "", "", "", "", "", "", "", "", "", "", "", "",
                        "Pizzeria", "", true, "", 7L, null)));
        when(repository("webfluxComandRepository", WebfluxComandRepository.class).findByStatusInAndIdAgency(any(), anyLong())).thenReturn(Flux.empty());
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "ingredientMapper", ingredientMapper);
    }

    private <T> T repository(String field, Class<T> type) {
        T mock = Mockito.mock(type);
        ReflectionTestUtils.setField(service, field, mock);
        return mock;
    }

    private static ProductR2dbc product(long id, int position) {
        return new ProductR2dbc(id, "P" + id, "", "", "", 2L, 7L, "", "", "|5|", true, position);
    }

    private ListToExport publicMenu() {
        return service.getAll(null, null, "pizzeria", false).block();
    }

    private ListToExport dashboard() {
        return service.getAll(null, 7L, null, true).block();
    }

    private static List<Object> ids(List<Object[]> entries) {
        return entries.stream().map(e -> e[0]).toList();
    }

    @Test
    void categoriesAndProductsFollowTheChosenOrder() {
        for (ListToExport menu : List.of(publicMenu(), dashboard())) {
            assertEquals(List.of(2L, 3L, 1L), ids(menu.getCategoriesList()));
            // a parità di posizione il più vecchio: l'ordine non cambia da una lettura all'altra
            assertEquals(List.of(11L, 12L, 13L, 10L), ids(menu.getProductsList()));
            CategoryDto pizze = (CategoryDto) menu.getCategoriesList().get(0)[1];
            assertEquals(List.of(11L, 12L, 13L, 10L), pizze.getProducts().stream().map(LongInteger::getLongValue).toList());
        }
    }

    /** L'app installata legge questo nome: non va cambiato. */
    @Test
    void productPositionKeepsItsJsonName() {
        ProductDto first = (ProductDto) publicMenu().getProductsList().get(0)[1];
        assertTrue(LegacyJson.newMapper().writeValueAsString(first).contains("\"position_progressive\":1"));
    }

    @Test
    void soldOutIngredientReachesTheCustomerWithItsStateAndAllergens() {
        List<Object[]> ingredients = publicMenu().getIngredientsList();
        assertEquals(1, ingredients.size());
        IngredientDto mozzarella = (IngredientDto) ingredients.get(0)[1];
        assertFalse(mozzarella.isAvailable());
        assertEquals(List.of(7), mozzarella.getAllergens());
    }
}
