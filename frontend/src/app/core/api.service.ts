import { HttpClient, HttpErrorResponse, HttpParams } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import {
  ApiError, InitiateUploadResponse, NetworkInfo, Page, PartUrlsResponse, PlaybackResponse, ResumeResponse, Video,
} from './models';

/** Thin typed wrapper over the video-api control-plane endpoints. */
@Injectable({ providedIn: 'root' })
export class ApiService {
  private readonly http = inject(HttpClient);

  networkInfo(): Promise<NetworkInfo> {
    return firstValueFrom(this.http.get<NetworkInfo>('/api/info'));
  }

  listVideos(page = 0, size = 24): Promise<Page<Video>> {
    const params = new HttpParams().set('page', page).set('size', size);
    return firstValueFrom(this.http.get<Page<Video>>('/api/videos', { params }));
  }

  getVideo(id: string): Promise<Video> {
    return firstValueFrom(this.http.get<Video>(`/api/videos/${id}`));
  }

  deleteVideo(id: string): Promise<void> {
    return firstValueFrom(this.http.delete<void>(`/api/videos/${id}`));
  }

  playback(id: string): Promise<PlaybackResponse> {
    return firstValueFrom(this.http.get<PlaybackResponse>(`/api/videos/${id}/playback`));
  }

  createUpload(body: {
    title: string; filename: string; sizeBytes: number; contentType: string; fingerprint: string;
  }): Promise<InitiateUploadResponse> {
    return firstValueFrom(this.http.post<InitiateUploadResponse>('/api/videos', body));
  }

  partUrls(id: string, partNumbers: number[]): Promise<PartUrlsResponse> {
    return firstValueFrom(this.http.post<PartUrlsResponse>(`/api/videos/${id}/parts/urls`, { partNumbers }));
  }

  resumeInfo(id: string): Promise<ResumeResponse> {
    return firstValueFrom(this.http.get<ResumeResponse>(`/api/videos/${id}/upload`));
  }

  completeUpload(id: string, parts: { partNumber: number; eTag: string }[] | null): Promise<Video> {
    return firstValueFrom(this.http.post<Video>(`/api/videos/${id}/upload/complete`, parts ? { parts } : {}));
  }

  abortUpload(id: string): Promise<void> {
    return firstValueFrom(this.http.delete<void>(`/api/videos/${id}/upload`));
  }
}

/** Extracts the API's JSON error (or a readable fallback) from anything thrown by HttpClient. */
export function apiError(e: unknown): ApiError {
  if (e instanceof HttpErrorResponse) {
    const body = e.error as Partial<ApiError> | null;
    if (body && typeof body === 'object' && body.code) {
      return { status: e.status, code: body.code, message: body.message ?? e.message, details: body.details };
    }
    if (e.status === 0) return { status: 0, code: 'NETWORK', message: 'Cannot reach the server' };
    return { status: e.status, code: 'HTTP_' + e.status, message: e.statusText || 'Request failed' };
  }
  return { status: -1, code: 'UNKNOWN', message: e instanceof Error ? e.message : String(e) };
}
