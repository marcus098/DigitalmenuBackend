package com.modules.authmodule.repository;

import com.modules.authmodule.model.AgencyJpa;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface AgencyRepository extends JpaRepository<AgencyJpa, Long> {
    Optional<AgencyJpa> findByIdAndDeleted(Long id, Boolean deleted);
    Optional<AgencyJpa> findByNameAndDeleted(String name, boolean deleted);

    /**
     * Locali il cui nome, reso adatto a un nome host (minuscolo, "_" → "-"), è uguale all'etichetta del sottodominio.
     * Più di un risultato = nomi che differiscono solo per maiuscole o trattini: il sottodominio è ambiguo.
     */
    @org.springframework.data.jpa.repository.Query(
            "select a from AgencyJpa a where a.deleted = false and lower(replace(a.name, '_', '-')) = :label")
    java.util.List<AgencyJpa> findByHostLabel(@org.springframework.data.repository.query.Param("label") String label);
    boolean existsByNameAndDeleted(String name, boolean deleted);
}
