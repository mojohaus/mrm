package org.codehaus.mojo.mrm.impl.maven;

/*
 * Copyright 2011 Stephen Connolly
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.maven.archetype.ArchetypeManager;
import org.apache.maven.archetype.catalog.ArchetypeCatalog;
import org.apache.maven.artifact.repository.metadata.Metadata;
import org.apache.maven.artifact.repository.metadata.io.xpp3.MetadataXpp3Reader;
import org.codehaus.mojo.mrm.api.maven.ArchetypeCatalogNotFoundException;
import org.codehaus.mojo.mrm.api.maven.Artifact;
import org.codehaus.mojo.mrm.api.maven.ArtifactNotFoundException;
import org.codehaus.mojo.mrm.api.maven.BaseArtifactStore;
import org.codehaus.mojo.mrm.api.maven.MetadataNotFoundException;
import org.codehaus.mojo.mrm.plugin.FactoryHelper;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.metadata.DefaultMetadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.MetadataRequest;
import org.eclipse.aether.resolution.MetadataResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.util.Optional.ofNullable;

/**
 * An {@link org.codehaus.mojo.mrm.api.maven.ArtifactStore} that serves content from a running Maven instance.
 */
public class ProxyArtifactStore extends BaseArtifactStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(ProxyArtifactStore.class);

    private final List<RemoteRepository> remoteRepositories;

    /**
     * A cache of what artifacts are present.
     */
    private final Map<String, Map<String, Artifact>> children = new HashMap<>();

    private final RepositorySystem repositorySystem;

    private final RepositorySystemSession repositorySystemSession;

    private final Supplier<ArchetypeManager> archetypeManager;

    /**
     * Creates a new instance.
     *
     * @param factoryHelper injected {@link FactoryHelper} instance
     */
    public ProxyArtifactStore(FactoryHelper factoryHelper) {
        this.repositorySystem = Objects.requireNonNull(factoryHelper.getRepositorySystem());
        this.archetypeManager = factoryHelper::getArchetypeManager;
        this.repositorySystemSession = Objects.requireNonNull(factoryHelper.getRepositorySystemSession());
        this.remoteRepositories = factoryHelper.getRemoteRepositories();
    }

    /**
     * Update the {@link #children} with a resolved artifact.
     *
     * @param artifact the artifact that was resolved.
     */
    private synchronized void addResolved(Artifact artifact) {
        String path =
                artifact.getGroupId().replace('.', '/') + '/' + artifact.getArtifactId() + "/" + artifact.getVersion();
        Map<String, Artifact> artifactMapper = this.children.computeIfAbsent(path, k -> new HashMap<>());
        artifactMapper.put(artifact.getName(), artifact);
        addResolved(path);
    }

    /**
     * Update the {@link #children} with a resolved path.
     *
     * @param path the path that was resolved.
     */
    private synchronized void addResolved(String path) {
        for (int index = path.lastIndexOf('/'); index > 0; index = path.lastIndexOf('/')) {
            String name = path.substring(index + 1);
            path = path.substring(0, index);
            Map<String, Artifact> artifactMapper = this.children.computeIfAbsent(path, k -> new HashMap<>());
            artifactMapper.put(name, null);
        }
        if (!(path == null || path.isEmpty())) {
            Map<String, Artifact> artifactMapper = this.children.computeIfAbsent("", k -> new HashMap<>());
            artifactMapper.put(path, null);
        }
    }

    @Override
    public synchronized Set<String> getGroupIds(String parentGroupId) {
        String path = parentGroupId.replace('.', '/');
        Map<String, Artifact> artifactMapper = this.children.get(path);
        if (artifactMapper == null) {
            return Collections.emptySet();
        }
        return artifactMapper.entrySet().stream()
                .filter(entry -> entry.getValue() == null)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    @Override
    public synchronized Set<String> getArtifactIds(String groupId) {
        String path = groupId.replace('.', '/');
        Map<String, Artifact> artifactMapper = this.children.get(path);
        if (artifactMapper == null) {
            return Collections.emptySet();
        }
        return artifactMapper.entrySet().stream()
                .filter(entry -> entry.getValue() == null)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    @Override
    public synchronized Set<String> getVersions(String groupId, String artifactId) {
        String path = groupId.replace('.', '/') + '/' + artifactId;
        Map<String, Artifact> artifactMapper = this.children.get(path);
        if (artifactMapper == null) {
            return Collections.emptySet();
        }
        return artifactMapper.entrySet().stream()
                .filter(entry -> entry.getValue() == null)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    @Override
    public synchronized Set<Artifact> getArtifacts(String groupId, String artifactId, String version) {
        String path = groupId.replace('.', '/') + '/' + artifactId + "/" + version;
        Map<String, Artifact> artifactMapper = this.children.get(path);
        if (artifactMapper == null) {
            return Collections.emptySet();
        }
        return artifactMapper.values().stream().filter(Objects::nonNull).collect(Collectors.toSet());
    }

    private File resolveArtifactFile(Artifact artifact) throws ArtifactNotFoundException {
        try {
            File file = ofNullable(repositorySystem
                            .resolveArtifact(
                                    repositorySystemSession,
                                    new ArtifactRequest(
                                            ResolverUtils.createArtifact(
                                                    repositorySystemSession.getArtifactTypeRegistry(), artifact),
                                            remoteRepositories,
                                            getClass().getSimpleName()))
                            .getArtifact())
                    .map(org.eclipse.aether.artifact.Artifact::getFile)
                    .filter(File::isFile)
                    .map(f -> {
                        try {
                            return f;
                        } finally {
                            addResolved(artifact);
                        }
                    })
                    .orElseThrow(() -> new ArtifactNotFoundException(artifact));
            LOGGER.debug("resolveArtifactFile({}) = {}", artifact, file.getAbsolutePath());
            return file;
        } catch (ArtifactResolutionException e) {
            throw new ArtifactNotFoundException(artifact, e);
        }
    }

    @Override
    public long getLastModified(Artifact artifact) throws ArtifactNotFoundException {
        return resolveArtifactFile(artifact).lastModified();
    }

    @Override
    public long getSize(Artifact artifact) throws ArtifactNotFoundException {
        return resolveArtifactFile(artifact).length();
    }

    @Override
    public InputStream get(Artifact artifact) throws IOException, ArtifactNotFoundException {
        return Files.newInputStream(resolveArtifactFile(artifact).toPath());
    }

    @Override
    public String getSha1Checksum(Artifact artifact) throws IOException, ArtifactNotFoundException {
        Path sha1File = Path.of(resolveArtifactFile(artifact).getPath() + ".sha1");
        if (Files.isRegularFile(sha1File)) {
            return new String(Files.readAllBytes(sha1File), StandardCharsets.US_ASCII);
        } else {
            return null;
        }
    }

    @Override
    public void set(Artifact artifact, InputStream content) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Metadata getMetadata(String path) throws MetadataNotFoundException {
        LinkedList<String> pathItems =
                new LinkedList<>(Arrays.asList(StringUtils.strip(path, "/").split("/")));

        String version;
        String artifactId;
        String groupId;

        org.eclipse.aether.metadata.Metadata.Nature metadataNature;

        if (pathItems.getLast().endsWith("-SNAPSHOT")) {
            // V level metadata request
            if (pathItems.size() < 3) {
                // at least we need G:A:V
                throw new MetadataNotFoundException(path);
            }
            metadataNature = org.eclipse.aether.metadata.Metadata.Nature.SNAPSHOT;
            version = pathItems.pollLast();
            artifactId = pathItems.pollLast();
        } else {
            // A or G level metadata request
            metadataNature = org.eclipse.aether.metadata.Metadata.Nature.RELEASE_OR_SNAPSHOT;
            version = null;
            artifactId = null;
        }

        groupId = String.join(".", pathItems);

        org.eclipse.aether.metadata.Metadata requestedMetadata =
                new DefaultMetadata(groupId, artifactId, version, "maven-metadata.xml", metadataNature);
        List<MetadataRequest> requests = new ArrayList<>();
        for (RemoteRepository repo : remoteRepositories) {
            MetadataRequest request = new MetadataRequest();
            request.setMetadata(requestedMetadata);
            request.setRepository(repo);
            requests.add(request);
        }

        List<MetadataResult> metadataResults = repositorySystem.resolveMetadata(repositorySystemSession, requests);

        Metadata resultMetadata = null;
        for (MetadataResult result : metadataResults) {
            if (!result.isResolved()) {
                continue;
            }
            Metadata metadata = readMetadata(result.getMetadata().getFile());
            if (metadata != null) {
                if (resultMetadata == null) {
                    resultMetadata = metadata;
                } else {
                    resultMetadata.merge(metadata);
                }
            }
        }

        if (resultMetadata == null) {
            throw new MetadataNotFoundException(path);
        }

        addResolved(path);
        return resultMetadata;
    }

    private Metadata readMetadata(File file) {
        try (InputStream in = Files.newInputStream(file.toPath())) {
            return new MetadataXpp3Reader().read(in);
        } catch (IOException | XmlPullParserException e) {
            LOGGER.warn("Error reading metadata from file: {}", file, e);
        }
        return null;
    }

    @Override
    public long getMetadataLastModified(String path) throws MetadataNotFoundException {
        Metadata metadata = getMetadata(path);
        if (metadata != null) {
            if (!(metadata.getGroupId() == null || metadata.getGroupId().isEmpty())
                    || !(metadata.getArtifactId() == null
                            || metadata.getArtifactId().isEmpty())
                    || !(metadata.getVersion() == null || metadata.getVersion().isEmpty())
                    || (metadata.getPlugins() != null && !metadata.getPlugins().isEmpty())
                    || (metadata.getVersioning() != null
                            && (!StringUtils.isEmpty(metadata.getVersioning().getLastUpdated())
                                    || !StringUtils.isEmpty(
                                            metadata.getVersioning().getLatest())
                                    || !StringUtils.isEmpty(
                                            metadata.getVersioning().getRelease())
                                    || (metadata.getVersioning().getVersions() != null
                                            && !metadata.getVersioning()
                                                    .getVersions()
                                                    .isEmpty())
                                    || (metadata.getVersioning().getSnapshot() != null)))) {
                return System.currentTimeMillis();
            }
        }
        throw new MetadataNotFoundException(path);
    }

    @Override
    public ArchetypeCatalog getArchetypeCatalog() {
        return archetypeManager.get().getLocalCatalog(repositorySystemSession);
    }

    @Override
    public long getArchetypeCatalogLastModified() throws ArchetypeCatalogNotFoundException {
        if (archetypeManager.get().getLocalCatalog(repositorySystemSession) != null) {
            return System.currentTimeMillis();
        } else {
            throw new ArchetypeCatalogNotFoundException();
        }
    }
}
