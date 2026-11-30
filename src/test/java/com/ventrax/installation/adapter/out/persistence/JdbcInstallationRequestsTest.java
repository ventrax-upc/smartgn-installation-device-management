package com.ventrax.installation.adapter.out.persistence;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.ventrax.installation.shared.application.port.out.InstallationStore;
import com.ventrax.installation.shared.domain.*;
import com.ventrax.installation.shared.domain.InstallationModels.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class JdbcInstallationRequestsTest {
    private final InstallationStore store = mock(InstallationStore.class);
    private final JdbcInstallationRequests requests = new JdbcInstallationRequests(store, null, null, null);
    private final Actor operator = new Actor(UUID.randomUUID(), Role.SUPERADMIN);

    @Test
    void optionsAreScopedToThePaidRequestCustomerAndActiveTargets() {
        UUID id = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        UUID property = UUID.randomUUID();
        UUID inactiveProperty = UUID.randomUUID();
        UUID point = UUID.randomUUID();

        when(store.findInstallation(id)).thenReturn(Optional.of(new Installation(
                id, customer, null, null, null, InstallationStatus.PENDING,
                null, Instant.EPOCH, null, 1)));
        when(store.paymentVerified(id)).thenReturn(true);
        when(store.listProperties(customer)).thenReturn(List.of(
                new Property(property, customer, "Home", "Address", "HOUSE", true, 0),
                new Property(inactiveProperty, customer, "Inactive", "Address", "HOUSE", false, 0)));
        when(store.listSupplyPointsByProperties(customer, List.of(property))).thenReturn(List.of(
                new SupplyPoint(point, property, "001", "Kitchen", true, 0),
                new SupplyPoint(UUID.randomUUID(), property, "002", "Garage", false, 0)));

        var options = requests.targetOptions(operator, id);
        assertEquals(1, options.size());
        assertEquals(property, options.getFirst().propertyId());
        assertEquals(point, options.getFirst().supplyPointId());
        when(store.paymentVerified(id)).thenReturn(false);
        assertThrows(DomainException.class, () -> requests.targetOptions(operator, id));
    }

    @Test
    void customerCannotQueryOperatorTargetOptions() {
        var customer = new Actor(UUID.randomUUID(), Role.USER);
        assertThrows(DomainException.class, () -> requests.targetOptions(customer, UUID.randomUUID()));
        verifyNoInteractions(store);
    }
}
