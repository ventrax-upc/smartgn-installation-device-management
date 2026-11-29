package com.ventrax.installation.installations.interfaces.rest;

import com.ventrax.installation.installations.application.InstallationOperations;
import com.ventrax.installation.shared.domain.Actor;
import com.ventrax.installation.shared.domain.InstallationModels.Installation;
import com.ventrax.installation.shared.domain.InstallationModels.InstallationStatus;
import com.ventrax.installation.shared.domain.ListWindow;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.HashMap;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/installations")
@Tag(name = "Installations", description = "SuperAdmin installation lifecycle operations")
public final class InstallationController {
    public record CreateInstallation(@NotNull UUID propertyId, @NotNull UUID pointId) {}

    public record AssignInstaller(@NotNull UUID installerId) {}

    public record ChangeStatus(@NotNull InstallationStatus status) {}

    public record ReassignInstaller(
            @NotNull UUID installerId,
            @NotNull @PositiveOrZero Long version,
            @NotBlank @Size(max = 1000) String reason) {}

    public record CorrectiveReviewRequest(
            @NotNull UUID installerId,
            @NotNull @PositiveOrZero Long version,
            @NotBlank @Size(max = 500) String reason) {}

    public record CancelInstallation(
            @NotNull @PositiveOrZero Long version, @NotBlank @Size(max = 1000) String reason) {}

    public record InstallationQueueItem(
            @com.fasterxml.jackson.annotation.JsonUnwrapped Installation installation,
            String propertyName,
            String pointName,
            String address) {}

    private record InstallationLocation(String propertyName, String pointName, String address) {}

    private final InstallationOperations operations;
    private final org.springframework.jdbc.core.JdbcTemplate db;

    public InstallationController(
            InstallationOperations operations, org.springframework.jdbc.core.JdbcTemplate db) {
        this.operations = operations;
        this.db = db;
    }

    @GetMapping
    @Operation(summary = "List installations administered by SuperAdmin")
    public List<InstallationQueueItem> list(
            @Parameter(hidden = true) @RequestAttribute("actor") Actor actor,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) InstallationStatus status) {
        var installations = operations.list(actor, new ListWindow(offset, limit), status);
        if (installations.isEmpty()) return List.of();

        var jdbc = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(db);
        var locations = new HashMap<UUID, InstallationLocation>();
        jdbc.query(
                """
                SELECT i.id, p.name, sp.location_name, COALESCE(p.address, r.exact_location) AS address
                FROM installations i
                LEFT JOIN properties p ON p.id = i.property_id
                LEFT JOIN supply_points sp ON sp.id = i.point_id AND sp.property_id = i.property_id
                LEFT JOIN installation_requests r ON r.request_id = i.id
                WHERE i.id IN (:ids)
                """,
                java.util.Map.of("ids", installations.stream().map(Installation::id).toList()),
                row -> {
                    locations.put(
                            row.getObject("id", UUID.class),
                            new InstallationLocation(
                                    row.getString("name"), row.getString("location_name"), row.getString("address")));
                });
        var missing = new InstallationLocation(null, null, null);
        return installations.stream().map(installation -> {
            var location = locations.getOrDefault(installation.id(), missing);
            return new InstallationQueueItem(
                    installation, location.propertyName(), location.pointName(), location.address());
        }).toList();
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get an installation and its confirmed lifecycle state")
    public java.util.Map<String, Object> get(
            @Parameter(hidden = true) @RequestAttribute("actor") Actor actor,
            @PathVariable UUID id) {
        Installation value = operations.get(actor, id);
        var metadata =
                db.queryForList(
                        "SELECT"
                            + " contact_name,contact_email,contact_phone,exact_location,payment_verified_at,scheduled_window_start,scheduled_window_end"
                            + " FROM installation_requests WHERE request_id=?",
                        id);
        return java.util.Map.of(
                "installation",
                value,
                "details",
                metadata.isEmpty() ? java.util.Map.of() : metadata.getFirst(),
                "installer",
                value.installerId() == null
                        ? java.util.Map.of()
                        : operationsInstaller(value.installerId()));
    }

    private Object operationsInstaller(UUID id) {
        return db.queryForMap(
                "SELECT first_name,last_name,phone,email FROM installers WHERE id=?", id);
    }

    @PostMapping("/{id}/assign")
    @Operation(summary = "Assign an enabled external IoT installer to a pending request")
    public Installation assign(
            @Parameter(hidden = true) @RequestAttribute("actor") Actor actor,
            @PathVariable UUID id,
            @Valid @RequestBody AssignInstaller request,
            @Parameter(hidden = true) @RequestAttribute("correlationId") UUID correlation) {
        return operations.assign(actor, id, request.installerId(), correlation);
    }

    @PostMapping("/{id}/complete")
    @Operation(
            summary = "Complete a confirmed installation exactly once",
            description =
                    "Requires the exact active association, confirmed provisioning and CONNECTED"
                            + " metadata with lastContact less than 30 seconds old and at most 5"
                            + " seconds in the future. Missing or stale connectivity prevents"
                            + " completion. Replays preserve the completion date.")
    public Installation complete(
            @io.swagger.v3.oas.annotations.Parameter(hidden = true) @RequestAttribute("actor")
                    Actor actor,
            @PathVariable UUID id,
            @io.swagger.v3.oas.annotations.Parameter(hidden = true)
                    @RequestAttribute("correlationId")
                    UUID correlation) {
        return operations.transition(actor, id, InstallationStatus.COMPLETED, correlation);
    }

    @PatchMapping("/{id}/status")
    @Operation(
            summary = "Start or complete an installation",
            description =
                    "Accepts IN_PROGRESS or COMPLETED. Completion requires the exact broker and"
                        + " Telemetry confirmations. Repeating a completed transition preserves its"
                        + " date.")
    public Installation transition(
            @Parameter(hidden = true) @RequestAttribute("actor") Actor actor,
            @PathVariable UUID id,
            @Valid @RequestBody ChangeStatus request,
            @Parameter(hidden = true) @RequestAttribute("correlationId") UUID correlation) {
        return operations.transition(actor, id, request.status(), correlation);
    }

    @PatchMapping("/{id}/reassign")
    @Operation(
            summary = "Replace the assigned installer before work starts",
            description =
                    "SuperAdmin only. Requires the current version and an administrative reason.")
    public Installation reassign(
            @Parameter(hidden = true) @RequestAttribute("actor") Actor actor,
            @PathVariable UUID id,
            @Valid @RequestBody ReassignInstaller request,
            @Parameter(hidden = true) @RequestAttribute("correlationId") UUID correlation) {
        return operations.reassign(
                actor, id, request.installerId(), request.version(), request.reason(), correlation);
    }

    @PostMapping("/{id}/corrective-review")
    @Operation(summary = "Coordinate a corrective installation review",
            description = "SuperAdmin only. Assigns a different accredited installer and preserves prior work.")
    public Installation correctiveReview(
            @Parameter(hidden = true) @RequestAttribute("actor") Actor actor,
            @PathVariable UUID id,
            @Valid @RequestBody CorrectiveReviewRequest request,
            @Parameter(hidden = true) @RequestAttribute("correlationId") UUID correlation) {
        return operations.requestCorrectiveReview(
                actor, id, request.installerId(), request.version(), request.reason(), correlation);
    }

    @PostMapping("/{id}/cancel")
    @Operation(
            summary = "Cancel an unfinished installation while preserving history",
            description =
                    "Requires SuperAdmin, current version and reason. If a device exists, revoke it"
                            + " first and wait for brokerConfirmed=true. Repeated cancellation is"
                            + " idempotent.")
    public Installation cancel(
            @Parameter(hidden = true) @RequestAttribute("actor") Actor actor,
            @PathVariable UUID id,
            @Valid @RequestBody CancelInstallation request,
            @Parameter(hidden = true) @RequestAttribute("correlationId") UUID correlation) {
        return operations.cancel(actor, id, request.version(), request.reason(), correlation);
    }
}
