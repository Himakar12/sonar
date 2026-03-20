package com.stablespringbootproject.service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import com.stablespringbootproject.dto.Stablerequest;
import com.stablespringbootproject.dto.Stableresponse;
import com.stablespringbootproject.dto.VendorRegisterRequest;
import com.stablespringbootproject.entity.Countryentity;
import com.stablespringbootproject.entity.Countryserviceentity;
import com.stablespringbootproject.entity.Requestlocation;
import com.stablespringbootproject.entity.Vehicleresponcemapping;
import com.stablespringbootproject.entity.Vendorapis;
import com.stablespringbootproject.entity.Vendorentity;
import com.stablespringbootproject.entity.vehiclerequestmapping;
import com.stablespringbootproject.repository.Countryrepo;
import com.stablespringbootproject.repository.Countryservicerepo;
import com.stablespringbootproject.repository.Vehiclerequestmappingrepo;
import com.stablespringbootproject.repository.VendorJsonMappingrepo;
import com.stablespringbootproject.repository.Vendorapirepo;
import com.stablespringbootproject.repository.Vendorrepo;

@Service
public class Stableservice {

    private static final Logger logger = LoggerFactory.getLogger(Stableservice.class);

    private final RestTemplate restTemplate;
    private final Countryrepo countryRepo;
    private final Countryservicerepo stableRepo;
    private final Vendorrepo vendorRepo;
    private final Vendorapirepo vendorApiRepository;
    private final VendorJsonMappingrepo jsonMappingRepo;
    private final Vehiclerequestmappingrepo vehicleRequestMappingRepo;

    public Stableservice(
            RestTemplate restTemplate,
            Countryrepo countryRepo,
            Countryservicerepo stableRepo,
            Vendorrepo vendorRepo,
            Vendorapirepo vendorApiRepository,
            VendorJsonMappingrepo jsonMappingRepo,
            Vehiclerequestmappingrepo vehicleRequestMappingRepo
    ) {
        this.restTemplate = restTemplate;
        this.countryRepo = countryRepo;
        this.stableRepo = stableRepo;
        this.vendorRepo = vendorRepo;
        this.vendorApiRepository = vendorApiRepository;
        this.jsonMappingRepo = jsonMappingRepo;
        this.vehicleRequestMappingRepo = vehicleRequestMappingRepo;
    }

    public Stableresponse fetchVehicle(Stablerequest stablerequest) {

        Countryentity country = countryRepo.findByCountryCode(stablerequest.getCountry())
                .orElseThrow(() -> new RuntimeException("Country Not Found"));

        List<Countryserviceentity> services =
                getActiveServices(country.getCountryCode());

        for (Countryserviceentity service : services) {
            try {
                Vendorentity vendor = findVendorOrThrow(stablerequest);

                List<Vendorapis> vendorApis = vendorApiRepository.findByVendorIdAndApiType(
                        vendor.getId(),
                        stablerequest.getApi_usage_type()
                );

                if (vendorApis == null || vendorApis.isEmpty()) {
                    logger.info("No Vendor API rows found for vendorId={} apiType={}", vendor.getId(), stablerequest.getApi_usage_type());
                } else {
                    for (Vendorapis va : vendorApis) {
                        logger.debug("Vendor API mapped: apiId={} apiUrl={} httpMethod={} contentType={}",
                                va.getApiId(), va.getApiUrl(), va.getHttpMethod(), va.getContentType());
                    }
                }
                Stableresponse response = getVehicleDetailsByVendorRegisteredVehicleAPI(
                        service, stablerequest, vendorApis
                );

                if (response != null) {
                    return response;
                }

            } catch (Exception e) {
                logger.error("Service failed for country : {}", service.getCountryCode(), e);
                throw e;
            }
        }

        throw new RuntimeException("vehicle not found");
    }

    private List<Countryserviceentity> getActiveServices(String countryCode) {

        return stableRepo.findByCountryCodeAndActiveTrue(countryCode);
    }

    private Vendorentity findVendorOrThrow(Stablerequest request) {

        Vendorentity vendor = vendorRepo.findByVendorNameIgnoreCaseAndPhoneNumber(
                request.getVendorname(),
                request.getPhone_number()
        );

        if (vendor == null) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "No Vendor Found for given name and phone number"
            );
        }

        return vendor;
    }

    private Stableresponse getVehicleDetailsByVendorRegisteredVehicleAPI(
            Countryserviceentity service,
            Stablerequest request,
            List<Vendorapis> vendorApis
    ) {

        for (Vendorapis vendorApi : vendorApis) {

            List<vehiclerequestmapping> requestMappings =
                    vehicleRequestMappingRepo.findByVendorIdAndApiId(
                            vendorApi.getVendorId(),
                            vendorApi.getApiId()
                    );

            Map<String, Object> vendorResponse =
                    callVendor(service, vendorApi, requestMappings, request);


            logger.debug("The response is {}", vendorResponse);

            if (vendorResponse != null) {

                List<Vehicleresponcemapping> mappings =
                        jsonMappingRepo.findByApiId(vendorApi.getApiId());

                Stableresponse response = mapVendorResponse(vendorResponse, mappings);

                response.setCountry(service.getCountryCode());

                return response;
            }
        }

        return null;
    }

    // --- Start of refactored 'callVendor' helper classes and methods ---

    /**
     * Helper class to hold extracted request parameters.
     */
    private static class RequestDetails {
        Map<String, String> pathVars = new HashMap<>();
        Map<String, String> queryParams = new HashMap<>();
        Map<String, String> headersMap = new HashMap<>();
        Map<String, Object> bodyJson = new HashMap<>();

        public Map<String, String> getPathVars() { return pathVars; }
        public Map<String, String> getQueryParams() { return queryParams; }
        public Map<String, String> getHeadersMap() { return headersMap; }
        public Map<String, Object> getBodyJson() { return bodyJson; }
    }

    /**
     * Helper class to hold HttpEntity and HttpMethod together.
     */
    private static class HttpEntityAndMethod {
        final HttpEntity<?> entity;
        final HttpMethod method;

        HttpEntityAndMethod(HttpEntity<?> entity, HttpMethod method) {
            this.entity = entity;
            this.method = method;
        }

        public HttpEntity<?> getEntity() { return entity; }
        public HttpMethod getMethod() { return method; }
    }

    private Map<String, Object> callVendor(
            Countryserviceentity service,
            Vendorapis vendorApi,
            List<vehiclerequestmapping> mappings,
            Stablerequest request
    ) {
        RequestDetails requestDetails = extractRequestDetails(mappings, request);

        String url = service.getBaseUrl() + vendorApi.getApiUrl();
        url = buildResolvedUrl(url, requestDetails, request);

        HttpHeaders headers = createRequestHeaders(requestDetails.getHeadersMap(), vendorApi);

        HttpEntityAndMethod entityAndMethod = createHttpEntityAndMethod(
                vendorApi, headers, requestDetails.getBodyJson()
        );

        logger.info("Calling URL : {} with method {}", url, entityAndMethod.getMethod());

        ResponseEntity<Map> responseEntity =
                restTemplate.exchange(java.net.URI.create(url), entityAndMethod.getMethod(), entityAndMethod.getEntity(), Map.class);

        return responseEntity.getBody();
    }

    private RequestDetails extractRequestDetails(List<vehiclerequestmapping> mappings, Stablerequest request) {
        RequestDetails details = new RequestDetails();
        for (vehiclerequestmapping m : mappings) {
            String value = getValueFromStableRequest(m.getStableField(), request, m.getConstantValue());
            if (value == null) continue;

            Requestlocation loc = m.getLocation();
            if (loc == null) continue;

            switch (loc) {
                case PATH:
                    handlePathParameter(details.pathVars, m.getExternalName(), value);
                    break;
                case QUERY:
                    details.queryParams.put(m.getExternalName(), value);
                    break;
                case HEADER:
                    details.headersMap.put(m.getExternalName(), value);
                    break;
                case BODY_JSON:
                    details.bodyJson.put(m.getExternalName(), value);
                    break;
            }
        }
        return details;
    }

    private void handlePathParameter(Map<String, String> pathVars, String externalName, String value) {
        pathVars.put(externalName, value);
        if (externalName != null && externalName.equalsIgnoreCase("vendorname")) {
            logger.debug("PATH var mapped: vendorname={}", value);
        }
    }

    private String buildResolvedUrl(String initialUrl, RequestDetails requestDetails, Stablerequest request) {
        String url = initialUrl;
        Map<String, String> pathVars = requestDetails.getPathVars();
        Map<String, String> queryParams = requestDetails.getQueryParams();

        // Path variable resolution
        Pattern templateVarPattern = Pattern.compile("\\{([^}]+)\\}");
        Matcher matcher = templateVarPattern.matcher(url);
        StringBuffer resolvedUrl = new StringBuffer();
        while (matcher.find()) {
            String placeholder = matcher.group(1);
            logger.debug("Resolving PATH placeholder: '{}'", placeholder);

            String value = getPathVarValue(pathVars, request, placeholder);
            if (value == null) {
                logger.error("Unresolved URL template(s) in: {}", url);
                logger.error("Available PATH vars from vehiclerequestmapping: {}", pathVars);
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Missing path variable mapping for '" + placeholder + "'. Provide it in vehiclerequestmapping (PATH) or in request payload."
                );
            }
            String encoded = urlEncode(value);
            matcher.appendReplacement(resolvedUrl, Matcher.quoteReplacement(encoded));
        }
        matcher.appendTail(resolvedUrl);
        url = resolvedUrl.toString();

        // Query parameter appending
        if (!queryParams.isEmpty()) {
            UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(url);
            queryParams.forEach(builder::queryParam);
            url = builder.toUriString();
        }
        return url;
    }

    private String getPathVarValue(Map<String, String> pathVars, Stablerequest request, String placeholder) {
        String value = getCaseInsensitive(pathVars, placeholder);
        boolean resolvedFromMapping = (value != null);

        if (value == null) {
            value = getFallbackPathVarValue(request, placeholder);
            if (value != null) {
                logger.debug("PATH var fallback (not in DB mapping): {}={}", placeholder, value);
            }
        }

        if (!resolvedFromMapping && value == null) {
             logger.warn("No value resolved for placeholder '{}'.", placeholder);
        }
        return value;
    }

    private String getFallbackPathVarValue(Stablerequest request, String placeholder) {
        String p = placeholder.trim().toLowerCase();
        switch (p) {
            case "vendorname":
                return request.getVendorname();
            case "vehiclenumber":
            case "vehicleno":
            case "vehicle_number":
                return request.getVehicleno();
            case "country":
            case "countrycode":
                return request.getCountry();
            default:
                return null;
        }
    }

    private HttpHeaders createRequestHeaders(Map<String, String> headersMap, Vendorapis vendorApi) {
        HttpHeaders headers = new HttpHeaders();
        headersMap.forEach(headers::add);

        if (vendorApi.getContentType() != null && !vendorApi.getContentType().isEmpty()) {
            try {
                headers.setContentType(MediaType.parseMediaType(vendorApi.getContentType()));
            } catch (org.springframework.http.InvalidMediaTypeException | org.springframework.util.InvalidMimeTypeException ex) {
                logger.warn("Invalid contentType in vendor_apis for apiId={} value='{}'. Skipping Content-Type header.",
                        vendorApi.getApiId(), vendorApi.getContentType());
            }
        }
        return headers;
    }

    private HttpEntityAndMethod createHttpEntityAndMethod(Vendorapis vendorApi, HttpHeaders headers, Map<String, Object> bodyJson) {
        String httpMethodValue = vendorApi.getHttpMethod();
        HttpMethod method;

        if (httpMethodValue == null || httpMethodValue.trim().isEmpty()) {
            method = HttpMethod.GET;
        } else {
            try {
                method = HttpMethod.valueOf(httpMethodValue.trim().toUpperCase());
            } catch (IllegalArgumentException ex) {
                logger.warn("Invalid HTTP method specified in vendor_apis for apiId={} value='{}'. Defaulting to GET.",
                        vendorApi.getApiId(), httpMethodValue, ex);
                method = HttpMethod.GET;
            }
        }

        HttpEntity<?> entity;
        if (method == HttpMethod.GET) {
            entity = new HttpEntity<>(headers);
        } else {
            entity = new HttpEntity<>(bodyJson, headers);
        }
        return new HttpEntityAndMethod(entity, method);
    }

    // --- End of refactored 'callVendor' helper classes and methods ---


    private String getCaseInsensitive(Map<String, String> map, String key) {
        if (map == null || key == null) return null;
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private String urlEncode(String value) {

        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.toString());
        } catch (Exception ex) {
            return value;
        }
    }

    private String getValueFromStableRequest(String stableField, Stablerequest req, String constantValue) {

        if (constantValue != null && !constantValue.isEmpty()) {
            return constantValue;
        }

        if (stableField == null) {
            return null;
        }

        switch (stableField.toUpperCase()) {

            case "VEHICLENO":
                return req.getVehicleno();

            case "COUNTRY":
                return req.getCountry();

            case "VENDORNAME":
                return req.getVendorname();

            case "PHONE_NUMBER":
                return req.getPhone_number();

            case "API_USAGE_TYPE":
                return req.getApi_usage_type();

            default:
                return null;
        }
    }

    private Stableresponse mapVendorResponse(
            Map<String, Object> vendorResponse,
            List<Vehicleresponcemapping> mappings
    ) {

        Stableresponse response = new Stableresponse();

        for (Vehicleresponcemapping mapping : mappings) {

            setIfPresent(
                    vendorResponse.get(mapping.getVehiclenumber()),
                    response::setVehiclenumber
            );

            setIfPresent(
                    vendorResponse.get(mapping.getMake()),
                    response::setMake
            );

            setIfPresent(
                    vendorResponse.get(mapping.getModel()),
                    response::setModel
            );

            setIfPresent(
                    vendorResponse.get(mapping.getYear()),
                    response::setYear
            );
        }

        return response;
    }

    private void setIfPresent(Object value, java.util.function.Consumer<String> setter) {

        if (value != null) {
            setter.accept(value.toString());
        }
    }

    public String registerVendor(VendorRegisterRequest request) {

        Countryentity country = countryRepo.findByCountryCode(request.getCountryCode())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Country Not Found for code: " + request.getCountryCode()
                ));

        Vendorentity existing =
                vendorRepo.findByVendorNameIgnoreCaseAndPhoneNumber(
                        request.getVendorName(),
                        request.getVendorPhone()
                );

        Vendorentity vendorToSave = (existing != null) ? existing : new Vendorentity();

        vendorToSave.setVendorName(request.getVendorName());
        vendorToSave.setPhoneNumber(request.getVendorPhone());

        if (vendorToSave.getActive() == null) {
            vendorToSave.setActive(true);
        }

        Vendorentity savedVendor = vendorRepo.save(vendorToSave);

        Vendorapis vendorApi = new Vendorapis();

        vendorApi.setVendorId(savedVendor.getId());
        vendorApi.setApiUrl(request.getApiUrl());
        vendorApi.setApiType(request.getApiUsageType());

        Vendorapis savedApi = vendorApiRepository.save(vendorApi);

        Vehicleresponcemapping mapping = new Vehicleresponcemapping();

        mapping.setCountryId(country.getId());
        mapping.setVendorId(savedVendor.getId());
        mapping.setApiId(savedApi.getApiId());
        mapping.setVehiclenumber(request.getVehicleNumberField());
        mapping.setMake(request.getMakeField());
        mapping.setModel(request.getModelField());
        mapping.setYear(request.getYearField());

        jsonMappingRepo.save(mapping);

        Countryserviceentity service = new Countryserviceentity();

        service.setCountryCode(request.getCountryCode());
        service.setBaseUrl(request.getBaseUrl());
        service.setActive(true);

        stableRepo.save(service);

        return "Vendor Registered Successfully";
    }

    public String registerVendorData(
            Vendorentity vendor,
            Vendorapis vendorApi,
            Vehicleresponcemapping mapping,
            Countryserviceentity service
    ) {

        Vendorentity savedVendor = vendorRepo.save(vendor);

        Vendorapis savedApi = vendorApiRepository.save(vendorApi);

        mapping.setApiId(savedApi.getApiId());

        jsonMappingRepo.save(mapping);

        stableRepo.save(service);

        logger.info("Vendor Registered Successfully");

        return "Vendor Registered Successfully";
    }
}