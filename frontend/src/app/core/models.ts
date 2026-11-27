export type VideoStatus =
  | 'INITIATED' | 'UPLOADING' | 'UPLOADED' | 'PROCESSING' | 'READY' | 'FAILED' | 'ABANDONED';

export const TERMINAL_STATUSES: readonly VideoStatus[] = ['READY', 'FAILED', 'ABANDONED'];
export const isTerminal = (s: VideoStatus) => TERMINAL_STATUSES.includes(s);

export interface Rendition { name: string; resolution: string; bandwidth: number; }

export interface Video {
  id: string;
  title: string;
  owner: string;
  status: VideoStatus;
  progress: number;
  sizeBytes: number;
  durationSec?: number;
  width?: number;
  height?: number;
  originalFilename?: string;
  thumbnailUrl?: string;
  renditions: Rendition[];
  error?: string;
  createdAt: string;
  updatedAt: string;
  readyAt?: string;
}

export interface Page<T> { items: T[]; page: number; size: number; totalItems: number; totalPages: number; }

export interface PartUrl { partNumber: number; url: string; }

export interface InitiateUploadResponse {
  videoId: string;
  uploadId: string;
  partSize: number;
  partCount: number;
  status: VideoStatus;
  parts: PartUrl[];
  urlsExpireAt: string;
}

export interface PartUrlsResponse { parts: PartUrl[]; expiresAt: string; }

export interface UploadedPart { partNumber: number; eTag: string; size: number; }

export interface ResumeResponse {
  videoId: string;
  uploadId?: string;
  status: VideoStatus;
  uploadActive: boolean;
  partSize: number;
  partCount: number;
  sizeBytes: number;
  uploadedParts: UploadedPart[];
  missingParts: number[];
  parts: PartUrl[];
  urlsExpireAt?: string;
}

export interface StatusEvent { videoId: string; status: VideoStatus; progress: number; error?: string; }

export interface PlaybackResponse {
  url: string;
  expiresAt: string;
  durationSec?: number;
  renditions: Rendition[];
}

export interface LoginResponse {
  accessToken: string;
  tokenType: string;
  expiresIn: number;
  username: string;
  roles: string[];
}

/** The API's single error shape. */
export interface ApiError {
  status: number;
  code: string;
  message: string;
  details?: Record<string, unknown>;
}

/** GET /api/info (public): where other devices on the same network can open the app. */
export interface NetworkInfo { currentUrl: string; networkUrls: string[]; source: 'env' | 'detected' | 'none'; }
