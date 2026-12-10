package ru.vk.itmo.scheduler.slotwise.university.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ru.vk.itmo.scheduler.slotwise.common.api.ApiPaths;
import ru.vk.itmo.scheduler.slotwise.university.UniversityCatalogWriteService;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.CreateUniversityDisciplineRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.CreateUniversityGroupRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.CreateUniversityRoomRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityDisciplineResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityEquipmentRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityEquipmentResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityGroupResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityRoomResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversitySupervisionRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversitySupervisionResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTeachingRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTeachingResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTimetableEntryRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UniversityTimetableEntryResponse;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UpdateUniversityDisciplineRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UpdateUniversityGroupRequest;
import ru.vk.itmo.scheduler.slotwise.university.api.dto.UpdateUniversityRoomRequest;

@RestController
@RequiredArgsConstructor
@RequestMapping(value = ApiPaths.ADMIN, produces = MediaType.APPLICATION_JSON_VALUE)
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "University administration", description = "ADMIN only; version checks apply only to groups, rooms and disciplines.")
public class AdminUniversityController {
    private final UniversityCatalogWriteService catalog;

    @PostMapping(value = "/groups", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createUniversityGroup", summary = "Create groups record")
    @ResponseStatus(HttpStatus.CREATED)
    public UniversityGroupResponse createUniversityGroup(
            @Valid @RequestBody CreateUniversityGroupRequest request) {
        return catalog.createGroup(request);
    }

    @PutMapping(value = "/groups/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "updateUniversityGroup", summary = "Update groups record")
    public UniversityGroupResponse updateUniversityGroup(
            @PathVariable("id") @Min(1) long id,
            @Valid @RequestBody UpdateUniversityGroupRequest request) {
        return catalog.updateGroup(id, request);
    }

    @DeleteMapping("/groups/{id}")
    @Operation(operationId = "deleteUniversityGroup", summary = "Delete groups record",
            description = "Reject records used by events; offer deactivation instead (UX-23).")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUniversityGroup(
            @PathVariable("id") @Min(1) long id,
            @RequestParam("expectedVersion") @PositiveOrZero long expectedVersion) {
        catalog.deleteGroup(id, expectedVersion);
    }

    @PostMapping(value = "/rooms", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createUniversityRoom", summary = "Create rooms record")
    @ResponseStatus(HttpStatus.CREATED)
    public UniversityRoomResponse createUniversityRoom(
            @Valid @RequestBody CreateUniversityRoomRequest request) {
        return catalog.createRoom(request);
    }

    @PutMapping(value = "/rooms/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "updateUniversityRoom", summary = "Update rooms record")
    public UniversityRoomResponse updateUniversityRoom(
            @PathVariable("id") @Min(1) long id,
            @Valid @RequestBody UpdateUniversityRoomRequest request) {
        return catalog.updateRoom(id, request);
    }

    @DeleteMapping("/rooms/{id}")
    @Operation(operationId = "deleteUniversityRoom", summary = "Delete rooms record",
            description = "Reject records used by events; offer deactivation instead (UX-23).")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUniversityRoom(
            @PathVariable("id") @Min(1) long id,
            @RequestParam("expectedVersion") @PositiveOrZero long expectedVersion) {
        catalog.deleteRoom(id, expectedVersion);
    }

    @PostMapping(value = "/disciplines", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createUniversityDiscipline", summary = "Create disciplines record")
    @ResponseStatus(HttpStatus.CREATED)
    public UniversityDisciplineResponse createUniversityDiscipline(
            @Valid @RequestBody CreateUniversityDisciplineRequest request) {
        return catalog.createDiscipline(request);
    }

    @PutMapping(value = "/disciplines/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "updateUniversityDiscipline", summary = "Update disciplines record")
    public UniversityDisciplineResponse updateUniversityDiscipline(
            @PathVariable("id") @Min(1) long id,
            @Valid @RequestBody UpdateUniversityDisciplineRequest request) {
        return catalog.updateDiscipline(id, request);
    }

    @DeleteMapping("/disciplines/{id}")
    @Operation(operationId = "deleteUniversityDiscipline", summary = "Delete disciplines record",
            description = "Reject records used by events; offer deactivation instead (UX-23).")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUniversityDiscipline(
            @PathVariable("id") @Min(1) long id,
            @RequestParam("expectedVersion") @PositiveOrZero long expectedVersion) {
        catalog.deleteDiscipline(id, expectedVersion);
    }

    @PostMapping(value = "/equipment", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createUniversityEquipment", summary = "Create equipment record")
    @ResponseStatus(HttpStatus.CREATED)
    public UniversityEquipmentResponse createUniversityEquipment(
            @Valid @RequestBody UniversityEquipmentRequest request) {
        return catalog.createEquipment(request);
    }

    @PutMapping(value = "/equipment/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "updateUniversityEquipment", summary = "Update equipment record")
    public UniversityEquipmentResponse updateUniversityEquipment(
            @PathVariable("id") @Min(1) long id,
            @Valid @RequestBody UniversityEquipmentRequest request) {
        return catalog.updateEquipment(id, request);
    }

    @DeleteMapping("/equipment/{id}")
    @Operation(operationId = "deleteUniversityEquipment", summary = "Delete equipment record",
            description = "Reject equipment referenced by rooms, event types or events.")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUniversityEquipment(
            @PathVariable("id") @Min(1) long id) {
        catalog.deleteEquipment(id);
    }

    @PostMapping(value = "/timetable", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createUniversityTimetableEntry", summary = "Create timetable record")
    @ResponseStatus(HttpStatus.CREATED)
    public UniversityTimetableEntryResponse createUniversityTimetableEntry(
            @Valid @RequestBody UniversityTimetableEntryRequest request) {
        return catalog.createTimetableEntry(request);
    }

    @PutMapping(value = "/timetable/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "updateUniversityTimetableEntry", summary = "Update timetable record")
    public UniversityTimetableEntryResponse updateUniversityTimetableEntry(
            @PathVariable("id") @Min(1) long id,
            @Valid @RequestBody UniversityTimetableEntryRequest request) {
        return catalog.updateTimetableEntry(id, request);
    }

    @DeleteMapping("/timetable/{id}")
    @Operation(operationId = "deleteUniversityTimetableEntry", summary = "Delete timetable record",
            description = "Remove the busy interval and invalidate affected planning sessions.")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUniversityTimetableEntry(
            @PathVariable("id") @Min(1) long id) {
        catalog.deleteTimetableEntry(id);
    }

    @PostMapping(value = "/teachings", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createUniversityTeaching", summary = "Create teaching link")
    @ResponseStatus(HttpStatus.CREATED)
    public UniversityTeachingResponse createUniversityTeaching(
            @Valid @RequestBody UniversityTeachingRequest request) {
        return catalog.createTeaching(request);
    }

    @DeleteMapping("/teachings/{id}")
    @Operation(operationId = "deleteUniversityTeaching", summary = "Delete teaching link")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUniversityTeaching(
            @PathVariable("id") @Min(1) long id) {
        catalog.deleteTeaching(id);
    }

    @PostMapping(value = "/supervisions", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createUniversitySupervision", summary = "Create supervision link")
    @ResponseStatus(HttpStatus.CREATED)
    public UniversitySupervisionResponse createUniversitySupervision(
            @Valid @RequestBody UniversitySupervisionRequest request) {
        return catalog.createSupervision(request);
    }

    @DeleteMapping("/supervisions/{studentId}/{supervisorId}")
    @Operation(operationId = "deleteUniversitySupervision", summary = "Delete supervision link")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUniversitySupervision(
            @PathVariable("studentId") @Min(1) long studentId,
            @PathVariable("supervisorId") @Min(1) long supervisorId) {
        catalog.deleteSupervision(studentId, supervisorId);
    }
}
