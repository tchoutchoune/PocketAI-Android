# The pinned llama.cpp mmap path normally uses MAP_POPULATE and WILLNEED.
# Preserve the original checkout and API; overlay only llama-model.cpp.
# Lazy CPU-only compact loads are deliberately demand-paged. Other callers
# retain upstream prefetch. Recheck this exact anchor on every engine bump.
function(pocketai_enable_demand_mmap llama_dir)
    set(upstream "${llama_dir}/src/llama-model.cpp")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${upstream}")
    file(READ "${upstream}" source)
    set(original "ml.init_mappings(true, use_mlock ? &pimpl->mlock_mmaps : nullptr);")
    string(FIND "${source}" "${original}" found)
    if(found EQUAL -1)
        message(FATAL_ERROR "PocketAI demand mmap needs review for this llama.cpp revision.")
    endif()
    string(REPLACE "${original}"
        "ml.init_mappings(!(params.load_mode == LLAMA_LOAD_MODE_MMAP && params.lazy_mode == LLAMA_LAZY_MODE_ON && !params.use_extra_bufts && params.n_gpu_layers == 0), use_mlock ? &pimpl->mlock_mmaps : nullptr);"
        source "${source}")
    set(overlay "${CMAKE_CURRENT_BINARY_DIR}/pocketai-overlay/llama-model.cpp")
    file(CONFIGURE OUTPUT "${overlay}" CONTENT "${source}" @ONLY)
    set_source_files_properties("${upstream}" TARGET_DIRECTORY llama PROPERTIES HEADER_FILE_ONLY TRUE)
    set_source_files_properties("${overlay}" TARGET_DIRECTORY llama PROPERTIES SKIP_UNITY_BUILD_INCLUSION ON)
    target_sources(llama PRIVATE "${overlay}")
endfunction()
