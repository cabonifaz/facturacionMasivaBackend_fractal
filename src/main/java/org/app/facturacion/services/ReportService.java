package org.app.facturacion.services;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.app.facturacion.application.mappers.ActivityReportRow;
import org.app.facturacion.application.mappers.ExcelReader;
import org.app.facturacion.domain.exceptions.SystemAPIException;
import org.app.facturacion.domain.exceptions.ValidationAPIException;
import org.app.facturacion.domain.models.FileModelDTO;
import org.app.facturacion.domain.models.ReportActivityDTO;
import org.eclipse.jdt.annotation.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import lombok.AllArgsConstructor;

@Service
@AllArgsConstructor
public class ReportService {

  private final Logger logger = LoggerFactory.getLogger(this.getClass());
  private final PDFService pdfService;
  private final Executor taskExecutor;

  public byte[] generateAllPdfsAsync(MultipartFile file) {

    this.logger.info("Processing file in service: {}", file.getOriginalFilename());

    ExcelReader reader = new ExcelReader();
    var rows = reader.readActivityReportDocument(file);

    this.logger.info("Lines read: {}", rows.size());

    record GroupingKey(String ocOs, String collaborator, String activityPeriod) {
    }

    @SuppressWarnings("null")
    Map<GroupingKey, List<ActivityReportRow>> groupedData = rows.stream()
        .collect(Collectors.groupingBy(row -> new GroupingKey(
            row.getOcOs(),
            row.getResourceName(),
            row.getServicePeriod())));

    this.logger.info("Groups {} found", groupedData.size());

    groupedData.forEach((key, rowsInGroup) -> {
      long uniquePeople = rowsInGroup.stream()
          .map(ActivityReportRow::getResourceName)
          .distinct()
          .count();

      if (uniquePeople > 1) {
        logger.error("Alert! {} group contains {} differente collaborators: {}",
            key.ocOs(),
            uniquePeople,
            rowsInGroup.stream().map(ActivityReportRow::getResourceName).collect(Collectors.toSet()));
        throw new ValidationAPIException("Se indentifico un reporte de actividades con 2 colaboradores diferentes");
      }
    });

    this.logger.info("Creating reports files...");

    // List of promises,this can create multiples reports at the same time
    List<CompletableFuture<FileModelDTO>> futures = groupedData.entrySet().stream()
        .map(entry -> CompletableFuture.supplyAsync(() -> {

          try {
            GroupingKey key = entry.getKey();
            ReportActivityDTO pdfDto = this.mapToDto(entry.getValue());

            this.logger.info("Generating PDF for: {}", pdfDto.getCollaborator());
            byte[] pdfBytes = pdfService.generatePdf(pdfDto);

            // Create file name
            String fileName = String.format("CELER - %s - %s - %s.pdf",
                key.ocOs(), pdfDto.getCollaborator(),
                key.activityPeriod() == null ? "Sin periodo" : key.activityPeriod())
                .replaceAll("[\\\\/:*?\"<>|]", "_");

            return FileModelDTO.builder()
                .filename(fileName)
                .fileBytes(pdfBytes)
                .build();
          } catch (Exception e) {
            this.logger.error("Error generating report for {}: {}",
                entry.getKey().collaborator(), e.getMessage());
            return null;
          }

        }, taskExecutor)) // This taskExecutor can create 5-10 reports, configuration at AsyncConfig
        .toList();

    // Wait for list of promises
    List<@NonNull FileModelDTO> completedPdfs = futures.stream()
        .map(CompletableFuture::join)
        .filter(java.util.Objects::nonNull)
        .toList();

    this.logger.info("All {} PDFs generated. Starting ZIP compression...", completedPdfs.size());

    // Compress files
    try (var baos = new ByteArrayOutputStream();
        var zos = new ZipOutputStream(baos)) {

      for (FileModelDTO pdfFile : completedPdfs) {
        ZipEntry zipEntry = new ZipEntry(pdfFile.getFilename());
        zos.putNextEntry(zipEntry);
        zos.write(pdfFile.getFileBytes());
        zos.closeEntry();
      }

      zos.finish();

      this.logger.info("Files compressed");

      return baos.toByteArray();

    } catch (Exception e) {
      logger.error("Error generating report zip", e);
      throw new SystemAPIException("Error generating reports", e);
    }
  }

  private ReportActivityDTO mapToDto(List<ActivityReportRow> rows) {
    if (rows.isEmpty())
      return new ReportActivityDTO();

    ActivityReportRow first = rows.get(0);
    ReportActivityDTO dto = new ReportActivityDTO();

    // Header Data
    dto.setCompany(first.getProvider() != null ? first.getProvider() : "CELER SAC");
    dto.setCollaborator(first.getResourceName());
    dto.setProfile(first.getResourceProfile());

    // Get current Date
    DateTimeFormatter formatter = DateTimeFormatter.ofPattern("MMM-yyyy", Locale.ENGLISH);
    String raw = LocalDate.now().format(formatter);
    String emissionDate = Character.toUpperCase(raw.charAt(0)) + raw.substring(1);

    dto.setEmissionDate(emissionDate);

    // Details
    List<ReportActivityDTO.ReportDetails> detailsList = new ArrayList<>();
    for (ActivityReportRow row : rows) {
      ReportActivityDTO.ReportDetails detail = new ReportActivityDTO.ReportDetails();

      detail.setTicket(row.getPucharseOrder());
      detail.setOs(row.getOcOs());
      detail.setVigencia(row.getVigencia());
      String activityPeriod = row.getServicePeriod();
      detail.setActivityPeriod(activityPeriod == null ? null : activityPeriod.replaceAll(
          "(\\d{2}/\\d{2}/\\d{4})\\s*-\\s*(\\d{2}/\\d{2}/\\d{4})", "$1 -\n$2"));

      // The new spreadsheet already supplies the complete initiative number and
      // name in one cell, so preserve it exactly as entered.
      detail.setInitiativeNumber(row.getInitiativeId());
      detail.setActivities(row.getActivities());

      detail.setDeliverable(row.getActivitiesDetails());
      detail.setManagement(row.getManagment());
      detail.setManager(row.getManager());

      detailsList.add(detail);
    }
    dto.setDetails(detailsList);

    return dto;
  }

}
