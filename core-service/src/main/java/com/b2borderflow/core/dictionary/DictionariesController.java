package com.b2borderflow.core.dictionary;

import com.b2borderflow.core.api.model.DictionaryView;
import com.b2borderflow.core.api.model.StageType;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP-слой справочников. Имя принимается строкой, чтобы неизвестный
 * справочник отдавался как {@code 404 NOT_FOUND}, а не ошибка разбора параметра.
 */
@RestController
public class DictionariesController {

    private final DictionaryService dictionaryService;

    public DictionariesController(DictionaryService dictionaryService) {
        this.dictionaryService = dictionaryService;
    }

    @GetMapping(path = "/internal/v1/dictionaries/{name}",
            produces = {MediaType.APPLICATION_JSON_VALUE, "application/problem+json"})
    public ResponseEntity<DictionaryView> getDictionary(
            @PathVariable("name") String name,
            @RequestParam(value = "stageType", required = false) StageType stageType) {
        return ResponseEntity.ok(dictionaryService.get(DictionaryService.parse(name), stageType));
    }
}
