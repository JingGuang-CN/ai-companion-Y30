package com.yoruprism.vmem;
parcelable MemoryHit;
// Owns embedding, persistence, time decay, and retrieval in a separate process.
interface IMemoryService {
    // Returns a 512-dimensional L2-normalized embedding.
    float[] embed(String text);
    // Types: fact=0, preference=1, event=2. Importance is in [0, 1].
    long write(String content, int type, float importance);
    // Returns top-k time-decayed matches above the engine's similarity threshold.
    List<MemoryHit> search(String query, int topK);
    List<MemoryHit> listAll();
    boolean delete(long id);
    int clear();
}