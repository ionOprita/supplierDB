package ro.sellfluence.emagapi;

/** Seller product id (ext_id), exact PNK, source campaign and eMAG performance code (1–5). */
public record CampaignRating(long offerId, String pnk, long campaignId, int performance) {}
