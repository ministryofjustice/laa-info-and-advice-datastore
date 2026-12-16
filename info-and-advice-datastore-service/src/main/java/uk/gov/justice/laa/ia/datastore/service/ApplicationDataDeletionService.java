package uk.gov.justice.laa.ia.datastore.service;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityNotFoundException;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.justice.laa.ia.datastore.audit.AuditAction;
import uk.gov.justice.laa.ia.datastore.entity.AddressEntity;
import uk.gov.justice.laa.ia.datastore.entity.ApplicationEntity;
import uk.gov.justice.laa.ia.datastore.entity.ClientDetailsEntity;
import uk.gov.justice.laa.ia.datastore.repository.ApplicationRepository;
import uk.gov.justice.laa.ia.datastore.repository.EventRepository;

/**
 * Deletes PII associated with an application whose data retention period has expired and marks it
 * as soft-deleted, each in its own transaction so a failure for one application does not roll back
 * others.
 */
@Component
@Slf4j
public class ApplicationDataDeletionService {
  /**
   * Replaces a deleted NI number so mi_reporting.client_details.has_ni_number stays true. It is a
   * marker that a number existed, not a real NI number.
   */
  static final String DELETED_NI_NUMBER_PLACEHOLDER = "XXXXXXXXX";

  private final ApplicationRepository applicationRepository;
  private final EventRepository eventRepository;
  private final SystemDrivenEventService systemDrivenEventService;

  /**
   * Constructor for ApplicationDataDeletionService.
   *
   * @param applicationRepository the repository for accessing application entities
   * @param eventRepository the repository for accessing event entities
   * @param systemDrivenEventService the service for recording system-driven events
   */
  public ApplicationDataDeletionService(
      ApplicationRepository applicationRepository,
      EventRepository eventRepository,
      SystemDrivenEventService systemDrivenEventService) {
    this.applicationRepository = applicationRepository;
    this.eventRepository = eventRepository;
    this.systemDrivenEventService = systemDrivenEventService;
  }

  /**
   * Re-fetches the application, nulls out its PII data (client details other than the year of
   * birth, address, and any related event history), and marks it as soft-deleted. Committed
   * independently of the caller's transaction (if any). If the application's eTag has changed since
   * it was read by the caller, the deletion is skipped rather than overwriting a concurrent change.
   *
   * @param applicationId the application to delete data for
   * @param expectedEtag the eTag the caller read the application with
   * @param source the name of the task recorded as the source of the audit event
   * @return true if the deletion was recorded, false if it was skipped due to an eTag change
   */
  @Transactional(Transactional.TxType.REQUIRES_NEW)
  public boolean deleteAndRecord(UUID applicationId, long expectedEtag, String source) {
    ApplicationEntity application =
        applicationRepository
            .findById(applicationId)
            .orElseThrow(
                () -> new EntityNotFoundException("Application not found: " + applicationId));
    if (application.getEtag() != expectedEtag) {
      log.warn(
          "Skipping data deletion for application with ID {}, eTag has changed since it was read "
              + "(expected {}, actual {})",
          applicationId,
          expectedEtag,
          application.getEtag());
      return false;
    }

    deleteClientDetailsPii(application.getClientDetails());
    Instant deletedAt = Instant.now();
    application.setDeleted(true);
    application.setDeletedAt(deletedAt);
    applicationRepository.save(application);

    for (var event : eventRepository.findByApplicationId(applicationId)) {
      event.setPiiData(null);
      eventRepository.save(event);
    }

    ObjectNode payload =
        JsonNodeFactory.instance
            .objectNode()
            .put("deleted", true)
            .put("deletedAt", deletedAt.toString());
    systemDrivenEventService.record(
        AuditAction.APPLICATION_DATA_DELETED,
        payload,
        application.getProviderOfficeCode(),
        application.getProviderFirmCode(),
        source,
        applicationId);
    return true;
  }

  private void deleteClientDetailsPii(ClientDetailsEntity clientDetails) {
    clientDetails.setFirstName(null);
    clientDetails.setLastName(null);
    // Retain only the year of birth so age analytics (mi_reporting.client_details.year_of_birth)
    // stay continuous. 1 January on a deleted application means "year only", not a real date.
    if (clientDetails.getDateOfBirth() != null) {
      clientDetails.setDateOfBirth(clientDetails.getDateOfBirth().withDayOfYear(1));
    }
    if (clientDetails.getNiNumber() != null) {
      clientDetails.setNiNumber(DELETED_NI_NUMBER_PLACEHOLDER);
    }
    AddressEntity address = clientDetails.getAddress();
    if (address != null) {
      address.setAddressLine1(null);
      address.setAddressLine2(null);
      address.setAddressLine3(null);
      address.setAddressLine4(null);
      address.setTownOrCity(null);
      address.setPostCode(null);
      address.setCounty(null);
    }
  }
}
