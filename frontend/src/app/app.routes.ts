import { Routes } from '@angular/router';
import { authGuard } from './core/auth.guard';

export const routes: Routes = [
  { path: 'login', loadComponent: () => import('./features/login/login').then((m) => m.Login), title: 'Sign in' },
  {
    path: 'videos', canActivate: [authGuard], title: 'Videos',
    loadComponent: () => import('./features/videos/videos').then((m) => m.Videos),
  },
  {
    path: 'upload', canActivate: [authGuard], title: 'Upload',
    loadComponent: () => import('./features/upload/upload').then((m) => m.Upload),
  },
  {
    path: 'watch/:id', canActivate: [authGuard], title: 'Watch',
    loadComponent: () => import('./features/watch/watch').then((m) => m.Watch),
  },
  { path: '', pathMatch: 'full', redirectTo: 'videos' },
  { path: '**', redirectTo: 'videos' },
];
